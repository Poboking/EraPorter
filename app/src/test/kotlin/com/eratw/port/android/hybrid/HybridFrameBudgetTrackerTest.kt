package com.eratw.port.android.hybrid

import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 帧预算账本（HYBRID-UI-W3B §7-7）的读数与接线用例。
 *
 * 两类断言：①纯账本算术（累计帧、超预算计数、环形窗口的 p95 / max / 最近一帧）；
 * ②挂进控制器后「开态记账、关态不记账」，且真实夹具一帧远低于 16ms 预算。
 */
class HybridFrameBudgetTrackerTest {

    @Test
    fun snapshotReportsTotalsAndNearestRankP95() {
        val tracker = HybridFrameBudgetTracker(budgetNanos = 100L, windowSize = 5)

        for (sample in longArrayOf(10L, 20L, 30L, 40L, 50L)) tracker.record(sample)
        val snapshot = tracker.snapshot()

        assertEquals(5L, snapshot.totalFrames)
        assertEquals(0L, snapshot.overBudgetFrames)
        assertEquals(50L, snapshot.lastNanos)
        assertEquals(50L, snapshot.maxNanos)
        // nearest-rank：5 个样本的第 95 百分位 = 下标 3 = 40。
        assertEquals(40L, snapshot.p95Nanos)
        assertEquals(5, snapshot.windowSamples)
        assertEquals(100L, snapshot.budgetNanos)
        assertTrue(snapshot.lastFrameWithinBudget)
        assertEquals(0f, snapshot.overBudgetRatio, 0.0001f)
    }

    @Test
    fun ringWindowEvictsOldestAndCountsOverBudgetFrames() {
        val tracker = HybridFrameBudgetTracker(budgetNanos = 100L, windowSize = 5)
        for (sample in longArrayOf(10L, 20L, 30L, 40L, 50L)) tracker.record(sample)

        tracker.record(200L)
        val snapshot = tracker.snapshot()

        // 窗口只剩 200 与后四个旧样本：排序 [20,30,40,50,200]，p95 下标 3 = 50。
        assertEquals(6L, snapshot.totalFrames)
        assertEquals(1L, snapshot.overBudgetFrames)
        assertEquals(200L, snapshot.lastNanos)
        assertEquals(200L, snapshot.maxNanos)
        assertEquals(50L, snapshot.p95Nanos)
        assertEquals(5, snapshot.windowSamples)
        assertEquals(1f / 6f, snapshot.overBudgetRatio, 0.0001f)
        assertFalse(snapshot.lastFrameWithinBudget)
    }

    @Test
    fun negativeDurationsClampToZero() {
        val tracker = HybridFrameBudgetTracker(budgetNanos = 100L, windowSize = 4)

        tracker.record(-5L)
        val snapshot = tracker.snapshot()

        assertEquals(1L, snapshot.totalFrames)
        assertEquals(0L, snapshot.lastNanos)
        assertEquals(0L, snapshot.maxNanos)
        assertEquals(0L, snapshot.p95Nanos)
    }

    @Test
    fun emptyTrackerAndInvalidWindowAreHandled() {
        val empty = HybridFrameBudgetTracker().snapshot()
        assertEquals(0L, empty.totalFrames)
        assertEquals(0, empty.windowSamples)
        assertEquals(0L, empty.p95Nanos)
        assertTrue(empty.lastFrameWithinBudget)

        var thrown: IllegalArgumentException? = null
        try {
            HybridFrameBudgetTracker(windowSize = 0)
        } catch (error: IllegalArgumentException) {
            thrown = error
        }
        assertNotNull(thrown)
    }

    /**
     * 控制器接线：关态一帧都不记；开态每帧都记（含静止缓存帧），且真实夹具远低于 16ms。
     */
    @Test
    fun controllerAccountsOpenFramesOnlyAndStaysFarBelowTheBudget() {
        val controller = HybridRenderController.createDefault()
        val screen = customTerminalScreen(2300)
        val metrics = testMetrics()

        controller.syncFrame(screen, "CUSTOM_TERMINAL", 1L, metrics)
        assertEquals(0L, controller.frameBudgetSnapshot().totalFrames)

        controller.setEnabled(true)
        var revision = 1L
        repeat(60) {
            val state = controller.syncFrame(screen, "CUSTOM_TERMINAL", revision++, metrics)
            assertTrue(state.enabled)
        }
        val snapshot = controller.frameBudgetSnapshot()

        assertEquals(60L, snapshot.totalFrames)
        assertEquals(60, snapshot.windowSamples)
        assertTrue(snapshot.maxNanos > 0L)
        assertTrue("max=" + snapshot.maxNanos, snapshot.maxNanos < HybridFrameBudgetTracker.DEFAULT_BUDGET_NANOS)
        assertTrue("p95=" + snapshot.p95Nanos, snapshot.p95Nanos < HybridFrameBudgetTracker.DEFAULT_BUDGET_NANOS)
        assertTrue(snapshot.lastFrameWithinBudget)
        assertEquals(0L, snapshot.overBudgetFrames)
    }

    /** 角色定制屏夹具（CUSTOM_TERMINAL 真帧结构：两行步进读数 + 编辑按钮行）。 */
    private fun customTerminalScreen(hp: Int): ConsoleScreen =
        ConsoleScreen(clientWidth = 100, maxLog = 200, heightLines = 20).apply {
            val bar = "▅".repeat(28)
            val read = " (" + hp.toString().padStart(5) + "/" + hp.toString().padStart(5) + ")"
            submit(
                listOf(
                    ScreenRows.line(ScreenRows.run("─".repeat(68))),
                    ScreenRows.textLine("  角色定制"),
                    ScreenRows.line(ScreenRows.run("─".repeat(68))),
                    ScreenRows.line(
                        ScreenRows.run("  体力"),
                        ScreenRows.run(bar),
                        ScreenRows.run(read),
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
}
