package com.eratw.port.android.hybrid

import com.eratw.port.android.resolveScreenFunctionKey
import com.eratw.port.core.screen.ScreenKey
import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.frame.FragmentFrame
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.FragmentSurfaceRegistry
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerClaim
import com.eratw.port.render.frame.LayerKind
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HybridRenderController 的纯 JVM 钉子（HYBRID-UI-1 W2 / Lane B 测试 B）。
 *
 * app 侧测试没有 Robolectric，所以每条断言都落在纯数据面：控制器吐出的
 * [HybridOverlayState]、假接管方的调用计数、命中闸的布尔读数。六类用例与波次契约一一对应：
 * 关态零侵入、开态帧驱动与脏检测、滚动对齐与裁切、命中闸精确仲裁、热切开关、分片死人开关。
 */
class HybridRenderControllerTest {

    /** 关态：一帧都不许碰接管方，命中一律放行，诊断字段保持「从未开过」的样子。 */
    @Test
    fun offStateNeverTouchesSurfacesAndNeverSwallows() {
        val controller = HybridRenderController()
        val surface = FakeSlotSurface("pkg.off")
        controller.registerSurface("pkg.off", surface)
        val screen = menuScreen()

        val state = controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)

        assertEquals(HybridOverlayState.OFF, state)
        assertEquals(HybridOverlayState.OFF, controller.state)
        assertEquals(HybridOverlayState.OFF, controller.currentState())
        assertNull(controller.lastDeliveryReport())
        assertEquals(0, surface.renderCalls)
        assertEquals(0, surface.claimsCalls)
        assertTrue(surface.renderBases.isEmpty())
        assertFalse(controller.interceptHit(0, 0))
        assertFalse(controller.interceptHit(1, 1))
        assertFalse(controller.interceptHit(99, 39))
    }

    /** 开态：每帧每个片段交付一次；四项脏键都没变时零重算；换发布代数才重算。 */
    @Test
    fun enabledFrameDeliversOnceAndOnlyRecomputesOnDirtyKey() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val surface = FakeSlotSurface("pkg.menu")
        controller.registerSurface("pkg.menu", surface)
        assertEquals(1, controller.surfaceCount())
        assertEquals(1, controller.registry.claimCount())

        val screen = menuScreen()
        val metrics = screen.gridMetrics
        val first = controller.syncFrame(screen, "MENU", 1L, metrics)
        val fragments = surface.lastFragments
        assertTrue(fragments.size >= 2)
        assertTrue(first.enabled)
        assertNotNull(surface.lastScreenKey)
        assertEquals(fragments.size, surface.renderCalls)
        val report = requireNotNull(controller.lastDeliveryReport())
        assertTrue(report.enabled)
        assertEquals(fragments.size, report.delivered)
        assertEquals(0, report.failures)

        val again = controller.syncFrame(screen, "MENU", 1L, metrics)
        val third = controller.syncFrame(screen, "MENU", 1L, metrics)
        assertSame(first, again)
        assertSame(first, third)
        assertEquals(fragments.size, surface.renderCalls)
        assertEquals(1, surface.claimsCalls)

        val bumped = controller.syncFrame(screen, "MENU", 2L, metrics)
        assertNotSame(first, bumped)
        assertEquals(2 * fragments.size, surface.renderCalls)
        assertEquals(2, surface.claimsCalls)
    }

    /** 滚动：槽位行抬到快照行口径（片段行 + 可见行基址），滚过视口后换算成空。 */
    @Test
    fun slotsShiftToSnapshotRowsAndClipOutBelowTheViewport() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val surface = FakeSlotSurface("pkg.scroll", emitSlot = true)
        controller.registerSurface("pkg.scroll", surface)

        val screen = ConsoleScreen(clientWidth = 40, maxLog = 200, heightLines = 3)
        screen.submit((0 until 10).map { index -> ScreenRows.textLine("A$index") })
        assertEquals(6, screen.visibleRowBase)

        val state = controller.syncFrame(screen, "SCROLL", 1L, screen.gridMetrics)
        val rect = surface.lastFragments.single().rect
        val slot = state.slots.single()
        assertEquals(0, rect.rowStart)
        assertEquals(rect.rowStart + 6, slot.rowStart)
        assertEquals(rect.rowEnd + 6, slot.rowEnd)
        assertEquals(rect.colStart, slot.colStart)
        assertEquals(rect.colEnd, slot.colEnd)
        assertEquals(6, surface.lastFrameBase)
        assertEquals(listOf(6), surface.renderBases)

        val placed = state.placedSlots().single().rect
        assertEquals(10f, placed.leftPx, 0f)
        assertEquals(20f, placed.topPx, 0f)
        assertEquals(330f, placed.rightPx, 0f)
        assertEquals(84f, placed.bottomPx, 0f)

        val scrolledPast = ConsoleGridMetrics(
            contentLeftPx = 10f,
            contentTopPx = 20f,
            cellWidthPx = 8f,
            lineHeightPx = 16f,
            visibleRowBase = 20,
            viewportRows = 4,
            viewportCols = 40,
        )
        val gone = controller.syncFrame(screen, "SCROLL", 1L, scrolledPast)
        assertEquals(1, gone.slots.size)
        assertTrue(gone.placedSlots().isEmpty())
        assertEquals(listOf(6, 6), surface.renderBases)
    }

    /** 命中闸：SWALLOW 吞、FORWARD 放行、片段外放行、关态后一律放行。 */
    @Test
    fun hitGateSwallowsOnlySwallowClaims() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val swallow = FakeSlotSurface("pkg.swallow", claimIndices = listOf(0))
        val forward = FakeSlotSurface("pkg.forward", claimIndices = listOf(1), hitPolicy = HitPolicy.FORWARD)
        controller.registerSurface("pkg.swallow", swallow)
        controller.registerSurface("pkg.forward", forward)

        val screen = menuScreen()
        controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)
        val fragments = swallow.lastFragments
        assertTrue(fragments.size >= 2)
        val swallowed = fragments[0].rect
        val forwarded = fragments[1].rect

        assertTrue(controller.interceptHit(swallowed.rowStart, swallowed.colStart))
        assertFalse(controller.interceptHit(forwarded.rowStart, forwarded.colStart))
        assertFalse(controller.interceptHit(swallowed.rowEnd + 5, swallowed.colStart))

        controller.setEnabled(false)
        assertEquals(HybridOverlayState.OFF, controller.state)
        assertFalse(controller.interceptHit(swallowed.rowStart, swallowed.colStart))
    }

    /**
     * 滚动屏的命中行口径：槽位用快照行，命中闸只认视口行，控制器负责折回。
     *
     * 夹具的可见行基址为 6（高度 3 行、灌 10 行），所以「快照行 6」才对应片段首行——
     * 若控制器偷懒把快照行直接喂给命中闸，这一击就会落空而滚屏玩家的点击全部穿透。
     */
    @Test
    fun hitResolutionUsesSnapshotRowsWhenTheScreenIsScrolled() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val surface = FakeSlotSurface("pkg.scrolled", claimIndices = listOf(0), emitSlot = true)
        controller.registerSurface("pkg.scrolled", surface)

        val screen = ConsoleScreen(clientWidth = 40, maxLog = 200, heightLines = 3)
        screen.submit((0 until 10).map { index -> ScreenRows.textLine("A$index") })
        assertEquals(6, screen.visibleRowBase)

        val state = controller.syncFrame(screen, "SCROLL", 1L, screen.gridMetrics)
        val rect = surface.lastFragments.single().rect
        val slot = state.slots.single()
        assertEquals(rect.rowStart + 6, slot.rowStart)
        assertEquals(rect.rowEnd + 6, slot.rowEnd)

        assertTrue(controller.interceptHit(slot.rowStart, slot.colStart))
        assertFalse(controller.interceptHit(slot.rowStart - 1, slot.colStart))
        assertFalse(controller.interceptHit(slot.rowEnd, slot.colStart))
    }

    /**
     * 行口径契约：命中闸只收**快照行**，换算只发生一次（P0-2）。
     *
     * 夹具可见行基址为 6，片段首行落在快照行 6。若哪天壳层或控制器又把「视口行」递进来
     * （例如先自己折一次、闸里再折一次），快照行 0 就会落空而滚屏命中整片错位，所以这里
     * 明确断言视口行 0 不吞、越界行不吞。
     */
    @Test
    fun interceptHitAcceptsSnapshotRowsOnlyAndRejectsOutOfRange() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val surface = FakeSlotSurface("pkg.rows", claimIndices = listOf(0), emitSlot = true)
        controller.registerSurface("pkg.rows", surface)

        val screen = ConsoleScreen(clientWidth = 40, maxLog = 200, heightLines = 3)
        screen.submit((0 until 10).map { index -> ScreenRows.textLine("A$index") })
        assertEquals(6, screen.visibleRowBase)

        val state = controller.syncFrame(screen, "SCROLL", 1L, screen.gridMetrics)
        val slot = state.slots.single()
        assertEquals(6, slot.rowStart)

        assertTrue(controller.interceptHit(slot.rowStart, slot.colStart))
        assertFalse(controller.interceptHit(slot.rowStart - 6, slot.colStart))
        assertFalse(controller.interceptHit(-1, slot.colStart))
        assertFalse(controller.interceptHit(10_000, slot.colStart))
        assertFalse(controller.interceptHit(slot.rowStart, slot.colEnd + 1))
    }

    /** 热切：关立刻断开命中，再开时同参数也必须重算（脏键被清空）。 */
    @Test
    fun hotToggleOffReleasesGateAndResyncRestoresIt() {
        val controller = HybridRenderController()
        val surface = FakeSlotSurface("pkg.toggle")
        controller.registerSurface("pkg.toggle", surface)
        val screen = menuScreen()
        val metrics = screen.gridMetrics

        controller.setEnabled(true)
        controller.syncFrame(screen, "MENU", 1L, metrics)
        val perFrame = surface.renderCalls
        assertTrue(perFrame >= 1)
        assertTrue(controller.interceptHit(0, 0))

        assertEquals(HybridOverlayState.OFF, controller.setEnabled(false))
        assertEquals(HybridOverlayState.OFF, controller.state)
        assertFalse(controller.interceptHit(0, 0))

        controller.setEnabled(true)
        val restored = controller.syncFrame(screen, "MENU", 1L, metrics)
        assertTrue(restored.enabled)
        assertEquals(perFrame * 2, surface.renderCalls)
        assertTrue(controller.interceptHit(0, 0))
    }

    /**
     * 死手开关：present 抛异常的包只摘掉自己那一格，同帧其它片段与命中闸照常。
     *
     * 第二帧不断言「抛异常包的 present 次数」：控制器每帧都按真实声明重 claim，而
     * FragmentSurfaceRegistry.claim 会清掉该包的摘除记录（给修好后的复归机会），
     * 所以「摘了就再也不调」在当前接线下达不到。这里钉的是与实现无关的三条不变量：
     * 它每帧都不进 resolved、每帧都不吃命中、健康包每帧照常交付。
     */
    @Test
    fun failingSurfaceIsDetachedWithoutBreakingTheHealthyOne() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val healthy = FakeSlotSurface("pkg.health", claimIndices = listOf(0))
        val broken = FakeSlotSurface("pkg.broken", claimIndices = listOf(1), throwOnPresent = true)
        controller.registerSurface("pkg.health", healthy)
        controller.registerSurface("pkg.broken", broken)

        val screen = menuScreen()
        val metrics = screen.gridMetrics
        controller.syncFrame(screen, "MENU", 1L, metrics)
        val fragments = broken.lastFragments
        assertTrue(fragments.size >= 2)
        val brokenRect = fragments[1].rect
        val healthyRect = fragments[0].rect

        val report = requireNotNull(controller.lastDeliveryReport())
        assertEquals(1, report.failures)
        assertEquals(1, report.delivered)
        assertTrue(report.resolved.none { it.claim.packageId == "pkg.broken" })
        assertEquals(1, report.resolved.count { it.claim.packageId == "pkg.health" })
        assertEquals(1, broken.renderCalls)
        assertEquals(1, healthy.renderCalls)
        assertFalse(controller.interceptHit(brokenRect.rowStart, brokenRect.colStart))
        assertTrue(controller.interceptHit(healthyRect.rowStart, healthyRect.colStart))

        controller.syncFrame(screen, "MENU", 2L, metrics)
        val second = requireNotNull(controller.lastDeliveryReport())
        // 每帧经 updateClaims 刷新声明时保留死手墓碑：第二帧不再重复触发已摘除片段的 present。
        assertEquals(0, second.failures)
        assertEquals(1, broken.renderCalls)
        assertEquals(1, second.resolved.size)
        assertTrue(second.resolved.none { it.claim.packageId == "pkg.broken" })
        assertEquals(1, second.resolved.count { it.claim.packageId == "pkg.health" })
        assertEquals(2, healthy.renderCalls)
        assertFalse(controller.interceptHit(brokenRect.rowStart, brokenRect.colStart))
        assertTrue(controller.interceptHit(healthyRect.rowStart, healthyRect.colStart))
    }

    @Test
    fun defaultControllerDrivesCustomTerminalSliceAndUpdatesHp() {
        val controller = HybridRenderController.createDefault()
        // 生产默认装配六个内置接管面：角色定制、商店主菜单、训练指令，加上状态屏、
        // 角色列表屏、存读档屏三个日常高频真屏切片（HYBRID-UI-W3B 阶段 1）。
        assertEquals(6, controller.surfaceCount())
        val metrics = ConsoleGridMetrics(
            contentLeftPx = 0f,
            contentTopPx = 0f,
            cellWidthPx = 8f,
            lineHeightPx = 16f,
            visibleRowBase = 0,
            viewportRows = 20,
            viewportCols = 100,
        )
        val frame1 = customTerminalScreen(hp = 2000)
        // 关态零侵入
        assertSame(HybridOverlayState.OFF, controller.syncFrame(frame1, "CUSTOM_TERMINAL", 1L, metrics))
        assertFalse(controller.interceptHit(3, 4))

        // 开态接管 CUSTOM_TERMINAL 体力/気力步进器与编辑按钮组
        controller.setEnabled(true)
        val state1 = controller.syncFrame(frame1, "CUSTOM_TERMINAL", 1L, metrics)
        assertTrue(state1.enabled)
        assertTrue(state1.placedSlots().isNotEmpty())
        val hpSlot1 = state1.slots.first { it.id == "stepper.体力" }
        val hpPayload1 = hpSlot1.payload as HybridFragmentPayload.Stepper
        assertEquals(2000, hpPayload1.value)
        assertEquals("1001", hpPayload1.increaseToken)
        assertTrue(controller.interceptHit(hpSlot1.rowStart, hpSlot1.colStart))
        assertFalse(controller.interceptHit(1, 2))

        // 模拟点击 [＋] 经 GameHost.submitButton 提交 "1001" → 下一帧体力 2000->2100
        val submitted = mutableListOf<String>()
        submitted += hpPayload1.increaseToken
        assertEquals(listOf("1001"), submitted)
        val frame2 = customTerminalScreen(hp = 2100)
        val state2 = controller.syncFrame(frame2, "CUSTOM_TERMINAL", 2L, metrics)
        val hpPayload2 = state2.slots.first { it.id == "stepper.体力" }.payload as HybridFragmentPayload.Stepper
        assertEquals(2100, hpPayload2.value)
    }

    /**
     * 商店屏的三层同帧叠加：按钮片 PANEL+SWALLOW、状态带 PANEL+FORWARD、标题行 DECOR+FORWARD。
     *
     * 这条用例同时钉住两件事：三层在**同一帧**共存（不是三种屏各出一层），以及层序换算到像素后
     * PANEL 先画、DECOR 后画（后画的在上面，但 DECOR 是穿透层）。
     */
    @Test
    fun shopSliceDeliversThreeLayersInOneFrame() {
        val controller = HybridRenderController.createDefault()
        controller.setEnabled(true)
        val screen = shopScreen()
        val state = controller.syncFrame(screen, "SHOW_SHOP", 1L, screen.gridMetrics)
        assertTrue(state.enabled)

        val buttons = state.slots.first { it.payload is HybridFragmentPayload.ButtonGroup }
        assertEquals(LayerKind.PANEL, buttons.layer)
        assertTrue(buttons.swallowHit)
        val group = buttons.payload as HybridFragmentPayload.ButtonGroup
        assertEquals(listOf("100", "200", "300", "400"), group.buttons.map { it.token })

        val status = state.slots.first { it.payload is HybridFragmentPayload.StatusBar }
        assertEquals(LayerKind.PANEL, status.layer)
        assertFalse(status.swallowHit)
        val statusBar = status.payload as HybridFragmentPayload.StatusBar
        assertTrue("状态带应承接原版状态读数：${statusBar.value}", statusBar.value.contains("所持金"))

        val decor = state.slots.first { it.layer == LayerKind.DECOR }
        assertFalse(decor.swallowHit)
        assertEquals("【主菜单】", (decor.payload as HybridFragmentPayload.DecorBadge).label)
        assertTrue(
            "DECOR 徽标应贴右上角：col=${decor.colStart}..${decor.colEnd}",
            decor.colEnd == 100 && decor.colStart == 88,
        )
        assertEquals("主菜单", group.heading)

        val layers = state.placedSlots().map { it.slot.layer }
        assertEquals(LayerKind.DECOR, layers.last())
        assertTrue(layers.dropLast(1).all { it == LayerKind.PANEL })
        assertTrue(controller.interceptHit(buttons.rowStart, buttons.colStart))
        // 徽标那一行没有可吞的 PANEL 声明（DECOR 是 FORWARD），点上去必须落回原版。
        assertFalse(controller.interceptHit(decor.rowStart, decor.colStart))
    }

    /** 训练指令屏只认自己的函数键：商店屏传进来时一片都不声明（空声明 = 不接管）。 */
    @Test
    fun trainCommandSliceAnswersOnlyItsOwnFunctionKey() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface(TrainCommandSurface.PACKAGE_ID, TrainCommandSurface())

        val shop = shopScreen()
        assertTrue(controller.syncFrame(shop, "SHOW_SHOP", 1L, shop.gridMetrics).slots.isEmpty())

        val screen = trainCommandScreen()
        val state = controller.syncFrame(screen, "SHOW_USERCOM", 2L, screen.gridMetrics)
        val group = state.slots.first { it.payload is HybridFragmentPayload.ButtonGroup }
            .payload as HybridFragmentPayload.ButtonGroup
        assertEquals(listOf("500", "600", "700"), group.buttons.map { it.token })
        assertTrue(state.slots.any { it.layer == LayerKind.DECOR })
    }

    /**
     * BASE 层槽位按**度量快照的视口**归一，而不是按屏幕实际行数。
     *
     * 夹具屏只有三行正文，视口却按十行给：若实现偷懒用屏行数铺底，行表短于视口时尾部落白，
     * 原版像素会从底下透出来。这里断言 rowEnd 恰为视口底（10）而不是屏行数（3）。
     */
    @Test
    fun baseLayerSlotIsStretchedToTheWholeViewport() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface(
            "pkg.base",
            FakeSlotSurface("pkg.base", claimIndices = listOf(0), emitSlot = true, slotLayer = LayerKind.BASE),
        )
        val metrics = ConsoleGridMetrics(
            contentLeftPx = 0f,
            contentTopPx = 0f,
            cellWidthPx = 8f,
            lineHeightPx = 16f,
            visibleRowBase = 0,
            viewportRows = 10,
            viewportCols = 40,
        )
        val state = controller.syncFrame(menuScreen(), "MENU", 1L, metrics)
        val slot = state.slots.single()
        assertEquals(LayerKind.BASE, slot.layer)
        assertEquals(0, slot.rowStart)
        assertEquals(10, slot.rowEnd)
        assertEquals(0, slot.colStart)
        assertEquals(40, slot.colEnd)
    }

    /** 片段级降级：同包两片里一片 present 抛异常，只丢那一格，另一片照常上屏。 */
    @Test
    fun failingFragmentOfASliceDropsOnlyThatSlot() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        val surface = FragileSliceSurface("pkg.partial", claimIndices = listOf(0, 1), failing = setOf(1))
        controller.registerSurface("pkg.partial", surface)

        val screen = menuScreen()
        val state = controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)
        val report = requireNotNull(controller.lastDeliveryReport())
        assertEquals(1, report.failures)
        assertEquals(1, report.delivered)
        assertEquals(listOf("header"), state.slots.map { it.id })
    }

    /** 多屏切换：换屏后不许残留上一屏的槽位（槽位集合按本帧 resolved 重算）。 */
    @Test
    fun switchingBetweenSlicesLeavesNoStaleSlots() {
        val controller = HybridRenderController.createDefault()
        controller.setEnabled(true)
        val shop = shopScreen()
        val shopState = controller.syncFrame(shop, "SHOW_SHOP", 1L, shop.gridMetrics)
        val shopTokens = shopState.slots
            .mapNotNull { (it.payload as? HybridFragmentPayload.ButtonGroup)?.buttons }
            .flatten()
            .map { it.token }
        assertEquals(listOf("100", "200", "300", "400"), shopTokens)

        val screen = trainCommandScreen()
        val state = controller.syncFrame(screen, "SHOW_USERCOM", 2L, screen.gridMetrics)
        val tokens = state.slots
            .mapNotNull { (it.payload as? HybridFragmentPayload.ButtonGroup)?.buttons }
            .flatten()
            .map { it.token }
        assertEquals(listOf("500", "600", "700"), tokens)
        val values = state.slots.mapNotNull { (it.payload as? HybridFragmentPayload.StatusBar)?.value }
        assertFalse(values.contains("第1日(一) 所持金:￥99,999"))
    }

    /**
     * 认屏函数键的全表回归（W3 真虫 #1）。
     *
     * 判据只有一条：**占位页 SYSTEM_TITLE 不许压过活着的功能函数**，其余情况 page 仍然优先
     * （等待态稳定键的意义就在于此）。
     */
    @Test
    fun resolveScreenFunctionKeyPrefersLiveFunctionOverWaitingPage() {
        assertEquals("SYSTEM_TITLE", resolveScreenFunctionKey("SYSTEM_TITLE", null))
        assertEquals("CUSTOM_TERMINAL", resolveScreenFunctionKey("CUSTOM_TERMINAL", "SYSTEM_TITLE"))
        assertEquals("CUSTOM_TERMINAL", resolveScreenFunctionKey("CUSTOM_TERMINAL", "system_title"))
        assertEquals("SHOW_SHOP", resolveScreenFunctionKey("UI_CHANNEL_END", "SHOW_SHOP"))
        assertEquals("SHOW_USERCOM", resolveScreenFunctionKey("IS_DEBUG", "SHOW_USERCOM"))
        assertEquals("MAIN", resolveScreenFunctionKey("MAIN", null))
        assertEquals("MAIN", resolveScreenFunctionKey("MAIN", ""))
        assertEquals("SHOW_SHOP", resolveScreenFunctionKey("", "SHOW_SHOP"))
        assertEquals("SYSTEM_TITLE", resolveScreenFunctionKey(null, "SYSTEM_TITLE"))
        assertNull(resolveScreenFunctionKey(null, null))
    }

    /**
     * 超时熔断端到端（§4.9 / R7）：同包两片里一片 present 超过阈值被摘进墓碑，
     * 本帧不落残帧、下一帧经 updateClaims 仍保持摘除，另一健康片始终正常上屏。
     */
    @Test
    fun timedOutFragmentIsDroppedAcrossFramesWhileHealthySiblingSurvives() {
        var nowMs = 1_000L
        val registry = FragmentSurfaceRegistry(clockMs = { nowMs }, fragmentTimeoutMs = 800L)
        val controller = HybridRenderController(registry)
        controller.setEnabled(true)
        val surface = SlowSliceSurface(
            packageId = "pkg.slow",
            claimIndices = listOf(0, 1),
            slowIndex = 1,
            advanceClock = { delta -> nowMs += delta },
            slowDeltaMs = 850L,
        )
        controller.registerSurface("pkg.slow", surface)

        val screen = menuScreen()
        val first = controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)
        val report1 = requireNotNull(controller.lastDeliveryReport())
        assertEquals(1, report1.timeouts)
        assertEquals(0, report1.failures)
        assertEquals(1, report1.delivered)
        assertEquals(listOf("header"), first.slots.map { it.id })

        val second = controller.syncFrame(screen, "MENU", 2L, screen.gridMetrics)
        val report2 = requireNotNull(controller.lastDeliveryReport())
        assertEquals(0, report2.timeouts)
        assertEquals(1, report2.delivered)
        assertEquals(listOf("header"), second.slots.map { it.id })
        assertEquals(1L, registry.stats().timeouts)
    }

    /**
     * 声明期异常只等于「本包这帧不接管」：不污染同帧健康包，也不升级成整帧降级。
     *
     * 断言落在三处：健康包槽位照旧、控制器失败计数 +1（诊断可见）、交付报告自身 failures 仍为 0
     * （异常在进注册表之前就被 claimsOf 吞掉，没走到交付循环）。
     */
    @Test
    fun throwingClaimsDisableOnlyThatPackage() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface("pkg.bad", FakeSlotSurface("pkg.bad", throwOnClaims = true))
        controller.registerSurface("pkg.good", FakeSlotSurface("pkg.good", claimIndices = listOf(0), emitSlot = true))

        val screen = menuScreen()
        val state = controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)

        assertTrue(state.enabled)
        assertEquals(1, state.slots.size)
        assertEquals(1, controller.failureCount())
        val report = requireNotNull(controller.lastDeliveryReport())
        assertEquals(0, report.failures)
        assertTrue(controller.interceptHit(state.slots.single().rowStart, state.slots.single().colStart))
    }

    /**
     * 历史回看时 BASE 层自动挂起（HYBRID-REFACTOR-1 P1-2）。
     *
     * 非贴底时槽位与命中闸都不许出现 BASE（不透明底色会盖死历史正文），但声明与交付照旧
     * ——报告里仍能看到它，滚回底部后下一帧自动恢复。挂起判据是屏的 viewport.atBottom。
     */
    @Test
    fun baseLayerSlotIsSuspendedWhileScrolledBack() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface(
            "pkg.base",
            FakeSlotSurface("pkg.base", claimIndices = listOf(0), emitSlot = true, slotLayer = LayerKind.BASE),
        )

        val scrolled = ConsoleScreen(clientWidth = 40, maxLog = 200, heightLines = 3)
        scrolled.submit((0 until 10).map { index -> ScreenRows.textLine("A$index") })
        assertTrue(scrolled.viewport.atBottom)
        // 真值源是 viewport.atBottom：别拿 visibleRowBase 推断贴底（绘制会多带几行上方余量，
        // 贴底时 visibleRowBase 也非零）。明确往上翻几行，才构造出「历史回看」。
        scrolled.viewport.scrollUp(3)
        assertFalse(scrolled.viewport.atBottom)
        val suspended = controller.syncFrame(scrolled, "SCROLL", 1L, scrolled.gridMetrics)
        assertTrue(suspended.slots.isEmpty())
        val report = requireNotNull(controller.lastDeliveryReport())
        assertEquals(1, report.resolved.size)
        assertEquals(LayerKind.BASE, report.resolved.single().claim.layer)
        assertFalse(controller.interceptHit(2, 0))

        val bottom = menuScreen()
        val restored = controller.syncFrame(bottom, "MENU", 2L, bottom.gridMetrics)
        assertEquals(1, restored.slots.size)
        assertEquals(LayerKind.BASE, restored.slots.single().layer)
    }

    /**
     * 整个混合阶段（提取/声明/交付/槽位组装）的异常必须在本类内消化成 OFF，不许抛给帧泵。
     *
     * UiFaultBreaker 按游戏主帧计，覆盖层抛异常会把游戏一起停掉。这里让注册表的时钟直接抛，
     * 命中交付循环，验证：返回 OFF、失败计数与异常类名可查、命中闸关闭、同一个坏帧不反复重试。
     */
    @Test
    fun exceptionInTheHybridStageDegradesToOffWithoutEscaping() {
        val registry = FragmentSurfaceRegistry(clockMs = { error("时钟炸了") })
        val controller = HybridRenderController(registry)
        controller.setEnabled(true)
        controller.registerSurface("pkg.any", FakeSlotSurface("pkg.any", claimIndices = listOf(0), emitSlot = true))
        val screen = menuScreen()

        val state = controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)
        assertSame(HybridOverlayState.OFF, state)
        assertSame(HybridOverlayState.OFF, controller.state)
        assertEquals(1, controller.failureCount())
        assertEquals("IllegalStateException", controller.lastFailureName())
        assertFalse(controller.interceptHit(0, 0))

        controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)
        assertEquals(1, controller.failureCount())
    }

    /** 商店屏多仪表 + 分区标题接线验证：status 的 extraGauges 与按钮组的 section 端到端贯通。 */
    @Test
    fun shopSliceWiresExtraGaugesAndSectionHeading() {
        val controller = HybridRenderController.createDefault()
        controller.setEnabled(true)
        val screen = multiGaugeShopScreen()
        val state = controller.syncFrame(screen, "SHOW_SHOP", 1L, screen.gridMetrics)

        val statusBar = state.slots
            .mapNotNull { it.payload as? HybridFragmentPayload.StatusBar }
            .first { it.extraItems.isNotEmpty() }
        assertEquals("体力", statusBar.title)
        assertEquals("2300 / 2300", statusBar.value)
        assertTrue(statusBar.extraItems.any { it.label == "气力" && it.current == 2000 && it.max == 2000 })

        val group = state.slots
            .mapNotNull { it.payload as? HybridFragmentPayload.ButtonGroup }
            .first()
        assertEquals("主菜单", group.heading)
    }
    /**
     * 提取读数必须跟着开态帧走，并在关态清空（HYBRID-UI-W3B 阶段 2 的可观测入口）。
     *
     * 读数与片段表来自同一次提取；这里只钉「有值 / 自洽 / 关态为 null」三件事，
     * 布局口径（识别/未识别怎么分）由 render 层的提取器用例负责。
     */
    @Test
    fun extractionStatsTrackTheEnabledFrameAndClearWhenOff() {
        val controller = HybridRenderController.createDefault()
        assertNull(controller.lastExtractionStats())
        controller.setEnabled(true)
        val screen = menuScreen()

        controller.syncFrame(screen, "MENU", 1L, screen.gridMetrics)

        val stats = requireNotNull(controller.lastExtractionStats())
        assertTrue(stats.totalRows > 0)
        assertEquals(stats.totalRows, stats.recognizedRows + stats.unrecognizedRows)
        assertEquals(0, stats.graphicRows)
        assertTrue(stats.shapeSignature.isNotEmpty())

        controller.setEnabled(false)
        assertNull(controller.lastExtractionStats())
    }

    /**
     * 跨滚屏的稳定身份：历史滚动后，同一片段的槽位 ID 完全不重建、快照行也不跳。
     *
     * 槽位 ID 只由稳定 (role, instance) 决定，跟行号无关；历史滚动只改 [ConsoleScreen.visibleRowBase]，
     * 片段在日志里的绝对行不变，所以 slot.rowStart/rowEnd 也必须保持不变 —— 一旦哪层又偷懒把行号
     * 混进身份，Compose 侧就会在滚屏时整片重组（key 变化 = 扔节点重建）。
     */
    @Test
    fun scrolledFramesKeepSlotIdsAndSnapshotRowsStable() {
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface(ShopMainSurface.PACKAGE_ID, ShopMainSurface())
        val screen = ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 8)
        screen.submit(
            (0 until 7).map { index -> ScreenRows.textLine("前置 " + index) } +
                listOf(
                    ScreenRows.textLine("【主菜单】"),
                    ScreenRows.textLine("  所持金: ￥99,999"),
                    ScreenRows.line(
                        ScreenRows.button("[100]", 100L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[200]", 200L),
                    ),
                    ScreenRows.textLine("第1日(一) 所持金:￥99,999"),
                ) +
                (0 until 3).map { index -> ScreenRows.textLine("后续 " + index) },
        )
        val firstBase = screen.visibleRowBase
        val first = controller.syncFrame(screen, "SHOW_SHOP", 1L, screen.gridMetrics)
        assertTrue(first.slots.isNotEmpty())

        screen.submit(listOf(ScreenRows.textLine("追加一行")))
        val secondBase = screen.visibleRowBase
        assertTrue("滚屏后可见行基址必须变化", secondBase > firstBase)

        val second = controller.syncFrame(screen, "SHOW_SHOP", 2L, screen.gridMetrics)

        val firstIds = first.slots.map { it.id }.sorted()
        val secondIds = second.slots.map { it.id }.sorted()
        assertEquals(firstIds, secondIds)
        for (id in firstIds) {
            val before = first.slots.first { it.id == id }
            val after = second.slots.first { it.id == id }
            assertEquals(before.rowStart, after.rowStart)
            assertEquals(before.rowEnd, after.rowEnd)
        }
    }
}

/**
 * 与 HybridOverlayLayoutTest 同款的等距几何：左 10、上 20、格宽 8、行高 16、列数取屏宽。
 *
 * 度量快照的可见行基址必须与屏一致，否则滚动裁剪会把整块槽位丢成 null。
 */
private val ConsoleScreen.gridMetrics: ConsoleGridMetrics
    get() = ConsoleGridMetrics(
        contentLeftPx = 10f,
        contentTopPx = 20f,
        cellWidthPx = 8f,
        lineHeightPx = 16f,
        visibleRowBase = this.visibleRowBase,
        viewportRows = visibleRows().size,
        viewportCols = clientWidth,
    )

/**
 * 三行夹具：标题行 + 双按钮行 + 正文行。
 *
 * 提取器按行形状切出至少 2 个片段；窗口富余时可见行基址恰为 0，
 * 快照行与视口行同号，命中闸的行口径没有平移差。
 */
/** 角色定制屏夹具：复现 CUSTOM_TERMINAL 的分隔线 + 体力/気力步进器 + 编辑按钮行。 */
private fun customTerminalScreen(hp: Int): ConsoleScreen =
    ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
        val bar = "▅".repeat(28)
        val hpRead = " (" + hp.toString().padStart(5) + "/" + hp.toString().padStart(5) + ")"
        submit(
            listOf(
                ScreenRows.line(ScreenRows.run("─".repeat(68))),
                ScreenRows.textLine("  角色定制"),
                ScreenRows.line(ScreenRows.run("─".repeat(68))),
                ScreenRows.line(
                    ScreenRows.run("  体力"),
                    ScreenRows.run(bar),
                    ScreenRows.run(hpRead),
                    ScreenRows.button("[－]", 1000L),
                    ScreenRows.button("[＋]", 1001L),
                ),
                ScreenRows.line(
                    ScreenRows.run("  気力"),
                    ScreenRows.run(bar),
                    ScreenRows.run(" ( 2000/ 2000)"),
                    ScreenRows.button("[－]", 1002L),
                    ScreenRows.button("[＋]", 1003L),
                ),
                ScreenRows.line(
                    ScreenRows.button("[2000]", 2000L),
                    ScreenRows.run(" "),
                    ScreenRows.button("[9999]", 9999L),
                ),
                ScreenRows.line(ScreenRows.run("─".repeat(68))),
            ),
        )
    }

private fun menuScreen(): ConsoleScreen =
    ConsoleScreen(clientWidth = 40, maxLog = 200, heightLines = 10).apply {
        submit(
            listOf(
                ScreenRows.textLine("【菜单】"),
                ScreenRows.line(
                    ScreenRows.pad(1),
                    ScreenRows.button("[－]", -1L),
                    ScreenRows.pad(1),
                    ScreenRows.button("[＋]", 1L),
                ),
                ScreenRows.textLine("AAAAAAAA"),
            ),
        )
    }

/**
 * 假接管方：只记账不画东西。
 *
 * 无副作用口径（HYBRID-REFACTOR-1 P0-3）：buildClaims 声明、renderSlots 每次只为自己这一片
 * 产槽位；不再有 beginFrame 清缓冲、drainSlots 取整帧产出的旧三方法。
 *
 * @param packageId 声明里的包标识（冲突仲裁与死手开关都按它匹配）
 * @param claimIndices 要接管的片段下标；空 = 全接管
 * @param hitPolicy 声明自带的命中策略
 * @param throwOnPresent true = renderSlots 直接抛异常（死手开关用例）
 * @param throwOnClaims true = buildClaims 直接抛异常（声明期异常隔离用例）
 * @param emitSlot true = 为自己这一片造一个槽位（滚动与 BASE 用例）
 * @param slotLayer 声明与槽位的层（BASE 用例验视口归一，其余用例用缺省 PANEL）
 */
private class FakeSlotSurface(
    private val packageId: String,
    private val claimIndices: List<Int> = emptyList(),
    private val hitPolicy: HitPolicy = HitPolicy.SWALLOW,
    private val throwOnPresent: Boolean = false,
    private val throwOnClaims: Boolean = false,
    private val emitSlot: Boolean = false,
    private val slotLayer: LayerKind = LayerKind.PANEL,
) : HybridSlotSurface {

    var renderCalls: Int = 0
        private set

    var claimsCalls: Int = 0
        private set

    var lastFragments: List<FragmentSnapshot> = emptyList()
        private set

    var lastScreenKey: ScreenKey? = null
        private set

    /** renderSlots 收到的可见行基址（应与 syncFrame 里的屏基址一致）。 */
    var lastFrameBase: Int = Int.MIN_VALUE
        private set

    /** renderSlots 收到的可见行基址序列（滚动用例验每帧换算）。 */
    val renderBases: MutableList<Int> = mutableListOf()

    override fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim> {
        claimsCalls += 1
        if (throwOnClaims) error("声明期故意抛异常")
        lastScreenKey = screenKey
        lastFragments = fragments
        val picked = if (claimIndices.isEmpty()) fragments.indices.toList() else claimIndices
        return picked.filter { it in fragments.indices }.map { index ->
            LayerClaim(
                packageId = packageId,
                fragmentId = fragments[index].id,
                layer = slotLayer,
                hitPolicy = hitPolicy,
            )
        }
    }

    override fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot> {
        renderCalls += 1
        lastFrameBase = frame.visibleRowBase
        renderBases += frame.visibleRowBase
        if (throwOnPresent) error("炸了：renderSlots 故意抛异常")
        if (!emitSlot) return emptyList()
        val rect = frame.fragment.rect
        return listOf(
            HybridFragmentSlot(
                id = "slot:1",
                rowStart = rect.rowStart + frame.visibleRowBase,
                rowEnd = rect.rowEnd + frame.visibleRowBase,
                colStart = rect.colStart,
                colEnd = rect.colEnd,
                swallowHit = true,
                payload = HybridFragmentPayload.InfoCard(title = "卡片", lines = listOf("一行")),
                layer = slotLayer,
            ),
        )
    }
}

/**
 * 会「半坏」的接管方：声明两片、按片段角色逐片吐槽，present 对 [failing] 里的片段抛异常。
 *
 * 用来钉控制器那一层**片段级**降级：注册表摘掉的是抛异常的那一片，同包另一片必须照常上屏，
 * 已经画出来的残帧不许跟着一起留在状态里。
 *
 * @param packageId 包标识
 * @param claimIndices 要接管的片段下标
 * @param failing present 要抛异常的片段下标集合
 */
private class FragileSliceSurface(
    private val packageId: String,
    private val claimIndices: List<Int>,
    private val failing: Set<Int>,
) : HybridSlotSurface {

    private var lastFragments: List<FragmentSnapshot> = emptyList()

    override fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim> {
        lastFragments = fragments
        return claimIndices.filter { it in fragments.indices }.map { index ->
            LayerClaim(packageId = packageId, fragmentId = fragments[index].id, layer = LayerKind.PANEL)
        }
    }

    override fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot> {
        val index = lastFragments.indexOfFirst { it.id == frame.fragment.id }
        if (index in failing) error("半坏片段故意抛异常：" + frame.fragment.id.role)
        val rect = frame.fragment.rect
        return listOf(
            HybridFragmentSlot(
                id = frame.fragment.id.role,
                rowStart = rect.rowStart + frame.visibleRowBase,
                rowEnd = rect.rowEnd + frame.visibleRowBase,
                colStart = rect.colStart,
                colEnd = rect.colEnd,
                swallowHit = true,
                payload = HybridFragmentPayload.InfoCard(title = frame.fragment.title, lines = emptyList()),
            ),
        )
    }
}

/**
 * 商店主菜单夹具（SHOW_SHOP 的真帧结构，见侦察报告 §3.1）。
 *
 * 五段行：标题行（【】前缀 → HEADER）、一条状态正文、两行按钮网格（8 颗按钮分两行）、
 * 末行状态带（含「所持金」→ 提取器判 STATUS）。刻意**不放分隔线**：两条分隔线之间 3..12 行
 * 会被判成纯信息面板，fixture 会整段变成 PANEL 而不是我们要的三层。
 */
private fun shopScreen(): ConsoleScreen =
    ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
        submit(
            listOf(
                ScreenRows.textLine("【主菜单】"),
                ScreenRows.textLine("  所持金: ￥99,999"),
                ScreenRows.textLine("  售罄"),
                ScreenRows.line(
                    ScreenRows.button("[100]", 100L),
                    ScreenRows.run(" "),
                    ScreenRows.button("[200]", 200L),
                ),
                ScreenRows.line(
                    ScreenRows.button("[300]", 300L),
                    ScreenRows.run(" "),
                    ScreenRows.button("[400]", 400L),
                ),
                ScreenRows.textLine("第1日(一) 所持金:￥99,999"),
            ),
        )
    }

/** 商店多仪表夹具：两行状态读数（体力/气力/TSP）+ 标题 + 按钮组，验证 extraGauges 与 section 贯通。 */
private fun multiGaugeShopScreen(): ConsoleScreen =
    ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
        submit(
            listOf(
                ScreenRows.textLine("体力 (2300/2300)  气力 (2000/2000)"),
                ScreenRows.textLine("TSP (100/100)  所持金: ￥99,999"),
                ScreenRows.textLine("【主菜单】"),
                ScreenRows.line(
                    ScreenRows.button("[100]", 100L),
                    ScreenRows.run(" "),
                    ScreenRows.button("[200]", 200L),
                ),
            ),
        )
    }

/** 模拟同包中单一片段 present 超时的替身：先产出槽位再推进假钟，验证残帧被丢弃且墓碑保活。 */
private class SlowSliceSurface(
    private val packageId: String,
    private val claimIndices: List<Int>,
    private val slowIndex: Int,
    private val advanceClock: (Long) -> Unit,
    private val slowDeltaMs: Long,
) : HybridSlotSurface {

    private var lastFragments: List<FragmentSnapshot> = emptyList()

    override fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim> {
        lastFragments = fragments
        return claimIndices.filter { it in fragments.indices }.map { index ->
            LayerClaim(packageId = packageId, fragmentId = fragments[index].id, layer = LayerKind.PANEL)
        }
    }

    override fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot> {
        val index = lastFragments.indexOfFirst { it.id == frame.fragment.id }
        if (index == slowIndex) advanceClock(slowDeltaMs)
        val rect = frame.fragment.rect
        return listOf(
            HybridFragmentSlot(
                id = frame.fragment.id.role,
                rowStart = rect.rowStart + frame.visibleRowBase,
                rowEnd = rect.rowEnd + frame.visibleRowBase,
                colStart = rect.colStart,
                colEnd = rect.colEnd,
                swallowHit = true,
                payload = HybridFragmentPayload.InfoCard(title = frame.fragment.title, lines = emptyList()),
            ),
        )
    }
}

/** 训练指令屏夹具（SHOW_USERCOM）：◆标题 + 时间行 + 三颗指令按钮 + 体力状态带。 */
private fun trainCommandScreen(): ConsoleScreen =
    ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
        submit(
            listOf(
                ScreenRows.textLine("◆和室"),
                ScreenRows.textLine("  時間: 昼"),
                ScreenRows.line(
                    ScreenRows.button("[500]", 500L),
                    ScreenRows.run(" "),
                    ScreenRows.button("[600]", 600L),
                ),
                ScreenRows.line(ScreenRows.button("[700]", 700L)),
                ScreenRows.textLine("体力 2300/2300"),
            ),
        )
    }
