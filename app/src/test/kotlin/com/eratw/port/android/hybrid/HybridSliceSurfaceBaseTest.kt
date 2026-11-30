package com.eratw.port.android.hybrid

import com.eratw.port.core.screen.ScreenKey
import com.eratw.port.core.screen.ScreenKeyBuilder
import com.eratw.port.core.screen.ScreenRow
import com.eratw.port.render.frame.FragmentControl
import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentRect
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HybridSliceSurfaceBase 的纯 JVM 钉子（HYBRID-UI-W3B 阶段 1）。
 *
 * 底座合并了原先三份重复骨架，所以这里不测「某个屏幕长什么样」，只测底座自己承诺的四件事：
 * 别名归一化、装饰徽标的几何、行基址平移、稳定槽位 ID（同角色多实例不碰撞），外加
 * shouldSkipFragment 这条阶段 2 要用的避让钩子。屏幕语义留在各自 Surface 的用例里。
 */
class HybridSliceSurfaceBaseTest {

    @Test
    fun aliasesAreTrimmedAndCaseInsensitiveAndUnknownFunctionDeclaresNothing() {
        val surface = ProbeSurface("pkg.probe", setOf(" probe ", "Probe_Alias"))
        val key = keyAt("PROBE")
        val header = snapshotOf(key.stableId, "header", FragmentKind.HEADER, FragmentRect(0, 1, 0, 100))

        assertEquals(1, surface.buildClaims(key, listOf(header)).size)
        assertEquals(1, surface.buildClaims(keyAt("PROBE_ALIAS"), listOf(header)).size)
        assertTrue(surface.buildClaims(keyAt("OTHER"), listOf(header)).isEmpty())
    }

    @Test
    fun decorBadgeSitsOnFirstRowRightCornerAndNeverSwallowsHit() {
        val surface = ProbeSurface("pkg.probe", setOf("PROBE"))
        val key = keyAt("PROBE")
        val header = snapshotOf(
            key.stableId,
            "header",
            FragmentKind.HEADER,
            FragmentRect(2, 3, 0, 60),
        ).copy(fullText = "探针标题")
        val button = snapshotOf(
            key.stableId,
            "buttons",
            FragmentKind.BUTTON_GROUP,
            FragmentRect(3, 4, 0, 100),
        ).copy(controls = listOf(FragmentControl("[A]", "1", 0, 3)))

        val claims = surface.buildClaims(key, listOf(header, button))
        val decorClaim = claims.first { it.fragmentId == header.id }
        assertEquals(LayerKind.DECOR, decorClaim.layer)
        assertEquals(HitPolicy.FORWARD, decorClaim.hitPolicy)

        val slots = surface.renderSlots(frameFor(header))
        assertEquals(1, slots.size)
        val slot = slots.single()
        assertEquals(LayerKind.DECOR, slot.layer)
        assertFalse(slot.swallowHit)
        assertEquals(1, slot.rowEnd - slot.rowStart)
        assertEquals(60, slot.colEnd)
        assertTrue(slot.colStart >= 60 - 12)
        assertEquals("探针标题", (slot.payload as HybridFragmentPayload.DecorBadge).label)
    }

    @Test
    fun panelSlotsTranslateViewportRowsIntoSnapshotRows() {
        val surface = ProbeSurface("pkg.probe", setOf("PROBE"))
        val key = keyAt("PROBE")
        val bar = snapshotOf(
            key.stableId,
            "status",
            FragmentKind.STATUS_BAR,
            FragmentRect(4, 5, 2, 40),
        ).copy(fullText = "体力 2300/2300")

        val slot = surface.renderSlots(frameFor(bar, visibleRowBase = 7)).single()

        assertEquals(11, slot.rowStart)
        assertEquals(12, slot.rowEnd)
        assertEquals(2, slot.colStart)
        assertEquals(40, slot.colEnd)
        assertEquals(LayerKind.PANEL, slot.layer)
    }

    @Test
    fun sameRoleWithDifferentInstanceGetsDistinctSlotIds() {
        val surface = ProbeSurface("pkg.probe", setOf("PROBE"))
        val key = keyAt("PROBE")
        val first = snapshotOf(
            key.stableId,
            "buttons",
            FragmentKind.BUTTON_GROUP,
            FragmentRect(0, 1, 0, 100),
        ).copy(controls = listOf(FragmentControl("[A]", "1", 0, 3)))
        val second = snapshotOf(
            key.stableId,
            "buttons",
            FragmentKind.BUTTON_GROUP,
            FragmentRect(2, 3, 0, 100),
        ).copy(
            id = com.eratw.port.render.frame.FragmentId(key.stableId, "buttons", 1),
            controls = listOf(FragmentControl("[B]", "2", 0, 3)),
        )

        assertEquals(2, surface.buildClaims(key, listOf(first, second)).size)
        val ids = listOf(first, second).flatMap { surface.renderSlots(frameFor(it)) }.map { it.id }

        assertEquals(listOf("buttons", "buttons#1"), ids)
        assertEquals(2, ids.toSet().size)
    }

    @Test
    fun skipHookReservesFragmentsWithoutDeclaringThem() {
        val surface = ProbeSurface("pkg.probe", setOf("PROBE"), skipStatus = true)
        val key = keyAt("PROBE")
        val header = snapshotOf(key.stableId, "header", FragmentKind.HEADER, FragmentRect(0, 1, 0, 100))
        val bar = snapshotOf(
            key.stableId,
            "status",
            FragmentKind.STATUS_BAR,
            FragmentRect(1, 2, 0, 100),
        ).copy(fullText = "体力 2300/2300")

        val claims = surface.buildClaims(key, listOf(header, bar))

        assertEquals(1, claims.size)
        assertEquals(LayerKind.DECOR, claims.single().layer)
        // 避让只发生在声明期：被跳过的片段没有任何声明，注册表因此不会把它交付给本包渲染。
        assertTrue(claims.none { it.fragmentId == bar.id })
    }

    @Test
    fun baseRendersOnlyDeclaredFragmentKindsAndKeepsDecorTargetSingleClaimed() {
        val surface = ProbeSurface("pkg.probe", setOf("PROBE"))
        val key = keyAt("PROBE")
        val header = snapshotOf(key.stableId, "header", FragmentKind.HEADER, FragmentRect(0, 1, 0, 100))
        val text = snapshotOf(key.stableId, "text", FragmentKind.TEXT_BLOCK, FragmentRect(1, 2, 0, 100))

        val claims = surface.buildClaims(key, listOf(header, text))

        // 标题行只被声明一次（DECOR），正文块不在底座缺省职责内。
        assertEquals(1, claims.size)
        assertEquals(LayerKind.DECOR, claims.single().layer)
        assertTrue(surface.renderSlots(frameFor(text)).isEmpty())
    }


    /**
     * 六个内置面都必须默认避让带图元的片段：面板会盖掉立绘，徽标会压住图右上角。
     *
     * 这份用例把「自动避让」钉在底座上而不是各屏自己的方言里：任何新屏继承底座即自动获得，
     * 不必每个 Surface 记得再写一遍判据。
     */
    @Test
    fun graphicFragmentsAreAvoidedByEveryBuiltinSurface() {
        val surfaces = listOf(
            "CUSTOM_TERMINAL" to CustomTerminalSurface(),
            "SHOW_SHOP" to ShopMainSurface(),
            "SHOW_USERCOM" to TrainCommandSurface(),
            "SHOW_STATUS" to StatusScreenSurface(),
            "SHOW_CHARA_LIST" to CharaListSurface(),
            "REAL_TIME_SAVE" to SaveLoadSurface(),
        )
        for ((function, surface) in surfaces) {
            val key = keyAt(function)
            val graphic = listOf(
                snapshotOf(key.stableId, "header", FragmentKind.HEADER, FragmentRect(0, 1, 0, 100))
                    .copy(fullText = "【标题】", hasGraphic = true),
                snapshotOf(key.stableId, "status", FragmentKind.STATUS_BAR, FragmentRect(1, 2, 0, 100))
                    .copy(fullText = "体力 2300/2300", hasGraphic = true),
                snapshotOf(key.stableId, "buttons", FragmentKind.BUTTON_GROUP, FragmentRect(2, 3, 0, 100))
                    .copy(controls = listOf(FragmentControl("[A]", "1", 0, 3)), hasGraphic = true),
            )
            assertTrue(
                surface.packageId + " 默认不许接管图文片段",
                surface.buildClaims(key, graphic).isEmpty(),
            )

            val plain = graphic.map { it.copy(hasGraphic = false) }
            assertTrue(
                surface.packageId + " 无图元时必须仍按原语义声明",
                surface.buildClaims(key, plain).isNotEmpty(),
            )
        }
    }

    /** 子类显式放行时，图文片段照常按 PANEL/DECOR 接管（底座只给开关，不替子类拍板）。 */
    @Test
    fun explicitOverrideAllowsGraphicTakeover() {
        val surface = AllowGraphicSurface()
        val key = keyAt("ALLOW")
        val graphic = listOf(
            snapshotOf(key.stableId, "header", FragmentKind.HEADER, FragmentRect(0, 1, 0, 100))
                .copy(hasGraphic = true),
            snapshotOf(key.stableId, "status", FragmentKind.STATUS_BAR, FragmentRect(1, 2, 0, 100))
                .copy(fullText = "体力 2300/2300", hasGraphic = true),
            snapshotOf(key.stableId, "buttons", FragmentKind.BUTTON_GROUP, FragmentRect(2, 3, 0, 100))
                .copy(controls = listOf(FragmentControl("[A]", "1", 0, 3)), hasGraphic = true),
        )

        val claims = surface.buildClaims(key, graphic)

        assertEquals(3, claims.size)
        assertEquals(1, claims.count { it.layer == LayerKind.DECOR })
        assertEquals(2, claims.count { it.layer == LayerKind.PANEL })
    }

    /** 显式放行探针：底座缺省方言 + 只把 allowGraphicPanelOverride 打开。 */
    private class AllowGraphicSurface : HybridSliceSurfaceBase("pkg.allow", setOf("ALLOW")) {
        override fun allowGraphicPanelOverride(fragment: FragmentSnapshot): Boolean = true
    }

    private fun keyAt(function: String): ScreenKey =
        ScreenKeyBuilder.build(function, emptyList<ScreenRow>())

    /**
     * 底座探针：不覆写任何方言即可跑通缺省口径，另开 skip 开关验避让钩子。
     *
     * @param packageId 包标识
     * @param functionNames 函数键别名（原样传入，验证底座自己 trim/大写）
     * @param skipStatus true = 状态带一律避让（模拟阶段 2 的 hasGraphic 自动避让）
     */
    private class ProbeSurface(
        packageId: String,
        functionNames: Set<String>,
        private val skipStatus: Boolean = false,
    ) : HybridSliceSurfaceBase(packageId, functionNames) {

        override fun shouldSkipFragment(fragment: FragmentSnapshot): Boolean =
            skipStatus && fragment.kind == FragmentKind.STATUS_BAR
    }
}
