package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.LayerKind
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色列表屏（SHOW_CHARA_LIST）真语料特征帧的接管面用例（HYBRID-UI-W3B 阶段 1）。
 *
 * 语料锚：能力表示.ERB:907 的 SHOW_CHARA_LIST，屏上识别锚是「（符合条件的角色：N名 M/K）」，
 * 每行一个角色、底部翻页。验收重点是三层分工：统计带放行、按钮组吞触摸、徽标只标屏。
 */
class CharaListSurfaceTest {

    @Test
    fun statusBandStaysForwardWhileCharacterAndPagingButtonsSwallow() {
        val controller = enabledController(CharaListSurface.PACKAGE_ID to CharaListSurface())

        val state = controller.syncFrame(charaListScreen(), "SHOW_CHARA_LIST", 1L, testMetrics())

        assertTrue(state.enabled)
        assertEquals(1, state.slots.count { it.payload is HybridFragmentPayload.DecorBadge })

        val groups = state.slots.filter { it.payload is HybridFragmentPayload.ButtonGroup }
        assertEquals(1, groups.size)
        val groupSlot = groups.single()
        assertEquals(LayerKind.PANEL, groupSlot.layer)
        assertTrue(groupSlot.swallowHit)
        val tokens = (groupSlot.payload as HybridFragmentPayload.ButtonGroup).buttons.map { it.token }
        assertEquals(listOf("1001", "1002", "888", "222"), tokens)

        val band = state.slots.first { it.layer == LayerKind.PANEL && it.payload !is HybridFragmentPayload.ButtonGroup }
        assertFalse(band.swallowHit)
    }

    /** 按钮组吞触摸、状态带放行：命中闸必须把两者区分开。 */
    @Test
    fun hitGateSwallowsTheButtonGroupOnly() {
        val controller = enabledController(CharaListSurface.PACKAGE_ID to CharaListSurface())
        val state = controller.syncFrame(charaListScreen(), "SHOW_CHARA_LIST", 1L, testMetrics())
        val group = state.slots.first { it.payload is HybridFragmentPayload.ButtonGroup }
        val band = state.slots.first { it.layer == LayerKind.PANEL && it.payload !is HybridFragmentPayload.ButtonGroup }

        assertTrue(controller.interceptHit(group.rowStart, group.colStart + 1))
        assertFalse(controller.interceptHit(band.rowStart, band.colStart + 1))
    }

    /** 明细版函数键同样命中本屏。 */
    @Test
    fun detailAliasAnswersTheSameScreen() {
        val controller = enabledController(CharaListSurface.PACKAGE_ID to CharaListSurface())

        val state = controller.syncFrame(charaListScreen(), "SHOW_CHARA_LIST_DT", 1L, testMetrics())

        assertTrue(state.slots.any { it.payload is HybridFragmentPayload.ButtonGroup })
    }

    @Test
    fun unrelatedFunctionLeavesTheOriginalScreenAlone() {
        val controller = enabledController(CharaListSurface.PACKAGE_ID to CharaListSurface())

        val state = controller.syncFrame(charaListScreen(), "SHOW_ITEM", 1L, testMetrics())

        assertTrue(state.enabled)
        assertTrue(state.slots.isEmpty())
    }

    /** 真帧：标题 / 统计带 / 统计读数 / 角色两行 / 翻页行。 */
    private fun charaListScreen(): ConsoleScreen =
        ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
            submit(
                listOf(
                    ScreenRows.textLine("◆角色列表"),
                    ScreenRows.textLine(" 主人公 体力 2300/2300 気力 2000/2000"),
                    ScreenRows.textLine("（符合条件的角色：12名 1/3）"),
                    ScreenRows.line(
                        ScreenRows.button("[001] 博丽灵梦", 1001L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[002] 雾雨魔理沙", 1002L),
                    ),
                    ScreenRows.line(
                        ScreenRows.button("[前页]", 888L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[后页]", 222L),
                    ),
                ),
            )
        }
}
