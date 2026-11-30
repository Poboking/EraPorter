package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.LayerKind
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 存读档屏（Real_Time_Save / SAVEGAME / LOADGAME）真语料特征帧的接管面用例。
 *
 * 语料锚：隨時操作存檔.ERB:6 的 @Real_Time_Save，屏上标题是「□ 存档管理 □」。这一屏全是操作
 * 按钮（模式 / 槽位 / 翻页），所以验收重点是：按钮组全部 PANEL + SWALLOW、标题只挂一个徽标、
 * 屏幕上的提示文本与槽位列表不被拆碎或误当状态带。
 */
class SaveLoadSurfaceTest {

    @Test
    fun everyButtonGroupSwallowsAndOnlyTheTitleCarriesABadge() {
        val controller = enabledController(SaveLoadSurface.PACKAGE_ID to SaveLoadSurface())

        val state = controller.syncFrame(saveLoadScreen(), "REAL_TIME_SAVE", 1L, testMetrics())

        assertTrue(state.enabled)
        val badges = state.slots.filter { it.payload is HybridFragmentPayload.DecorBadge }
        assertEquals(1, badges.size)
        assertEquals(LayerKind.DECOR, badges.single().layer)
        assertEquals("□ 存档管理 □", (badges.single().payload as HybridFragmentPayload.DecorBadge).label)

        val groups = state.slots.filter { it.payload is HybridFragmentPayload.ButtonGroup }
        assertTrue(groups.size >= 2)
        assertTrue(groups.all { it.layer == LayerKind.PANEL && it.swallowHit })
        val tokens = groups.flatMap { (it.payload as HybridFragmentPayload.ButtonGroup).buttons.map { b -> b.token } }
        assertTrue(tokens.contains("1001"))
        assertTrue(tokens.contains("9999"))
        assertTrue(state.slots.none { it.payload is HybridFragmentPayload.StatusBar })
    }

    @Test
    fun hitGateSwallowsTheSlotButtons() {
        val controller = enabledController(SaveLoadSurface.PACKAGE_ID to SaveLoadSurface())
        val state = controller.syncFrame(saveLoadScreen(), "REAL_TIME_SAVE", 1L, testMetrics())
        val group = state.slots.first { it.payload is HybridFragmentPayload.ButtonGroup }

        assertTrue(controller.interceptHit(group.rowStart, group.colStart + 1))
    }

    /** 存档屏的标题徽标是 FORWARD：点标题不该被覆盖层截胡。 */
    @Test
    fun titleBadgeNeverSwallowsHit() {
        val controller = enabledController(SaveLoadSurface.PACKAGE_ID to SaveLoadSurface())
        val state = controller.syncFrame(saveLoadScreen(), "REAL_TIME_SAVE", 1L, testMetrics())
        val badge = state.slots.first { it.payload is HybridFragmentPayload.DecorBadge }

        assertFalse(controller.interceptHit(badge.rowStart, badge.colStart))
    }

    /** 三个别名（真实入口 + 两个历史方向键）都必须进同一屏。 */
    @Test
    fun bothHistoricalAliasesAnswerTheSameScreen() {
        val controller = enabledController(SaveLoadSurface.PACKAGE_ID to SaveLoadSurface())

        for (function in listOf("SAVEGAME", "LOADGAME")) {
            val state = controller.syncFrame(saveLoadScreen(), function, 1L, testMetrics())
            assertTrue(function, state.slots.any { it.payload is HybridFragmentPayload.ButtonGroup })
        }
    }

    @Test
    fun unrelatedFunctionLeavesTheOriginalScreenAlone() {
        val controller = enabledController(SaveLoadSurface.PACKAGE_ID to SaveLoadSurface())

        val state = controller.syncFrame(saveLoadScreen(), "SHOW_ITEM", 1L, testMetrics())

        assertTrue(state.slots.isEmpty())
    }

    /** 真帧：标题 / 提示 / 模式按钮 / 槽位提示 / 槽位按钮 / 翻页按钮。 */
    private fun saveLoadScreen(): ConsoleScreen =
        ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
            submit(
                listOf(
                    ScreenRows.textLine("□ 存档管理 □"),
                    ScreenRows.textLine("【请先在下方选择您要进行的操作】"),
                    ScreenRows.line(
                        ScreenRows.button("[保存到文件]", 1001L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[读取文件]", 1002L),
                    ),
                    ScreenRows.textLine("  请选择槽位"),
                    ScreenRows.line(
                        ScreenRows.button("[001]", 2001L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[002]", 2002L),
                    ),
                    ScreenRows.line(
                        ScreenRows.button("[前页]", 9994L),
                        ScreenRows.run(" "),
                        ScreenRows.button("[后页]", 9999L),
                    ),
                ),
            )
        }
}
