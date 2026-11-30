package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.LayerKind
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态屏（SHOW_STATUS）真语料特征帧的接管面用例（HYBRID-UI-W3B 阶段 1）。
 *
 * 屏上特征取自 INFO.ERB 与 4.981 的日常状态屏：日期时间行、地点行、按钮行、体力/気力/法力读数行。
 * 这一屏的验收重点不是「槽位长什么样」，而是**只动外缘**：状态带与标题徽标可接管，正文与按钮组
 * 不接管，且没有任何槽位吞触摸 —— 状态带底下压着原版的能力显示 / 换装入口。
 */
class StatusScreenSurfaceTest {

    @Test
    fun statusBandAndTitleBadgeAreTakenButNothingSwallowsHit() {
        val controller = enabledController(StatusScreenSurface.PACKAGE_ID to StatusScreenSurface())

        val state = controller.syncFrame(statusScreen(), "SHOW_STATUS", 1L, testMetrics())

        assertTrue(state.enabled)
        val badges = state.slots.filter { it.payload is HybridFragmentPayload.DecorBadge }
        assertEquals(1, badges.size)
        assertEquals(LayerKind.DECOR, badges.single().layer)
        assertFalse(badges.single().swallowHit)

        val panels = state.slots.filter { it.layer == LayerKind.PANEL }
        assertTrue(panels.isNotEmpty())
        assertTrue(panels.all { it.payload is HybridFragmentPayload.StatusBar })
        assertTrue(state.slots.none { it.swallowHit })
    }

    /** 展开版函数键是同一屏的另一种调用形态，别名归一化后必须同样命中。 */
    @Test
    fun bodyAliasAnswersTheSameScreen() {
        val controller = enabledController(StatusScreenSurface.PACKAGE_ID to StatusScreenSurface())

        val state = controller.syncFrame(statusScreen(), "SHOW_STATUS_BODY", 1L, testMetrics())

        assertTrue(state.slots.any { it.payload is HybridFragmentPayload.DecorBadge })
        assertTrue(state.slots.any { it.layer == LayerKind.PANEL })
    }

    /** 别的函数键进同一活屏时本包一句话都不说，原版绘制零打扰。 */
    @Test
    fun unrelatedFunctionLeavesTheOriginalScreenAlone() {
        val controller = enabledController(StatusScreenSurface.PACKAGE_ID to StatusScreenSurface())

        val state = controller.syncFrame(statusScreen(), "SHOW_ITEM", 1L, testMetrics())

        assertTrue(state.enabled)
        assertTrue(state.slots.isEmpty())
    }

    /** 状态带是 PANEL + FORWARD：点它必须继续落到原版 tap 链。 */
    @Test
    fun statusBandHitFallsThroughToTheOriginalTapChain() {
        val controller = enabledController(StatusScreenSurface.PACKAGE_ID to StatusScreenSurface())
        val state = controller.syncFrame(statusScreen(), "SHOW_STATUS", 1L, testMetrics())
        val band = state.slots.first { it.layer == LayerKind.PANEL }

        assertFalse(controller.interceptHit(band.rowStart, band.colStart + 1))
    }

    /** 状态屏真帧：日期时间 / 地点 / 按钮行 / 体力気力法力读数行（100 列 x 20 行）。 */
    private fun statusScreen(): ConsoleScreen =
        ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
            submit(
                listOf(
                    ScreenRows.textLine(" 5月 3日(水) 午前 (丑时一刻) 天气: 晴 气温: 23.4℃"),
                    ScreenRows.textLine(" 博丽神社 境内"),
                    ScreenRows.line(
                        ScreenRows.button("[－]", 3001L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[Status]", 803L),
                    ),
                    ScreenRows.textLine(" 主人 体力(2300/2300) 気力(2000/2000) 法力( 500/ 500)"),
                ),
            )
        }
}
