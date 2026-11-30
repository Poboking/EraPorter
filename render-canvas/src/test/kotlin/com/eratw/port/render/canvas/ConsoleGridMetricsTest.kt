package com.eratw.port.render.canvas

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * 坐标桥的正反换算钉子（HYBRID-UI-1 / A1）。
 *
 * 覆盖四类边界：视口内正常换算、随滚动裁剪（上下半出）、完全滚出、像素反算的
 * 左/上留白与右/下越界。覆盖层与命中闸都只依赖这两个纯函数，这里钉住后
 * 两层就不必各自再算一遍几何。
 */
class ConsoleGridMetricsTest {

    /** 正文左沿 10px、首行顶沿 20px、半角 8×16px、视口 10 行 × 40 列、顶行 = 快照第 100 行。 */
    private fun metrics(): ConsoleGridMetrics = ConsoleGridMetrics(
        contentLeftPx = 10f,
        contentTopPx = 20f,
        cellWidthPx = 8f,
        lineHeightPx = 16f,
        visibleRowBase = 100,
        viewportRows = 10,
        viewportCols = 40,
    )

    /**
     * 同一几何换行表：4 行覆盖快照 100..103。
     *
     * 第 0 行 6px 是压扁的纯图行，第 1 行 24px 是底对齐挪高的行，第 2、3 行回到 16px。
     * 行表路径下 top/bottom 直接取表值，不再加 [ConsoleGridMetrics.contentTopPx]、也不再乘
     * [ConsoleGridMetrics.lineHeightPx]。
     */
    private fun rowTableMetrics(visibleRowBase: Int = 100): ConsoleGridMetrics = metrics().copy(
        visibleRowBase = visibleRowBase,
        rowTopsPx = floatArrayOf(20f, 26f, 50f, 66f),
        rowHeightsPx = floatArrayOf(6f, 24f, 16f, 16f),
    )

    @Test
    fun visibleRectAddsContentOffsetAndTranslatesRows() {
        val rect = metrics().gridRectToPx(102, 104, 3, 7)
        assertEquals(34f, rect?.leftPx)
        assertEquals(52f, rect?.topPx)
        assertEquals(66f, rect?.rightPx)
        assertEquals(84f, rect?.bottomPx)
    }

    @Test
    fun rectAboveViewportIsClippedToTopEdge() {
        val rect = metrics().gridRectToPx(98, 103, 0, 2)
        assertEquals(10f, rect?.leftPx)
        assertEquals(20f, rect?.topPx)
        assertEquals(26f, rect?.rightPx)
        assertEquals(68f, rect?.bottomPx)
    }

    @Test
    fun rectBelowViewportIsClippedToBottomEdge() {
        val rect = metrics().gridRectToPx(107, 112, 0, 2)
        assertEquals(132f, rect?.topPx)
        assertEquals(180f, rect?.bottomPx)
    }

    @Test
    fun fullyScrolledOutRectIsDropped() {
        assertNull(metrics().gridRectToPx(80, 90, 0, 4))
        assertNull(metrics().gridRectToPx(110, 112, 0, 4))
    }

    @Test
    fun columnsAreClippedIntoViewport() {
        val rect = metrics().gridRectToPx(100, 101, -2, 45)
        assertEquals(10f, rect?.leftPx)
        assertEquals(330f, rect?.rightPx)
    }

    @Test
    fun emptyOrDegenerateInputsReturnNull() {
        assertNull(metrics().gridRectToPx(102, 102, 0, 4))
        assertNull(metrics().gridRectToPx(102, 104, 5, 5))
        assertNull(metrics().gridRectToPx(102, 104, 40, 45))
        assertNull(metrics().copy(cellWidthPx = 0f).gridRectToPx(102, 104, 0, 4))
        assertNull(metrics().copy(viewportRows = 0).gridRectToPx(102, 104, 0, 4))
    }

    @Test
    fun pixelToCellRoundTripsVisibleRectOrigin() {
        assertEquals(102 to 3, metrics().pxToGridCell(34f, 52f))
    }

    @Test
    fun pixelInLeftOrTopPaddingIsNull() {
        assertNull(metrics().pxToGridCell(9f, 52f))
        assertNull(metrics().pxToGridCell(34f, 19f))
    }

    @Test
    fun pixelOnViewportRightOrBottomEdgeIsNull() {
        assertNull(metrics().pxToGridCell(330f, 52f))
        assertNull(metrics().pxToGridCell(34f, 180f))
        assertEquals(109 to 39, metrics().pxToGridCell(329f, 179f))
    }

    @Test
    fun pixelCellAgreesWithRectForEveryVisibleRow() {
        val m = metrics()
        for (row in 100 until 110) {
            val rect = m.gridRectToPx(row, row + 1, 0, 1)!!
            assertEquals(row to 0, m.pxToGridCell(rect.leftPx, rect.topPx))
        }
    }

    @Test
    fun rowTableRectUsesRowTableBands() {
        val m = rowTableMetrics()
        val spanning = m.gridRectToPx(101, 103, 0, 2)
        assertEquals(10f, spanning?.leftPx)
        assertEquals(26f, spanning?.topPx)
        assertEquals(26f, spanning?.rightPx)
        assertEquals(66f, spanning?.bottomPx)
        val flattened = m.gridRectToPx(100, 101, 0, 40)
        assertEquals(10f, flattened?.leftPx)
        assertEquals(20f, flattened?.topPx)
        assertEquals(330f, flattened?.rightPx)
        assertEquals(26f, flattened?.bottomPx)
        val bottomAligned = m.gridRectToPx(103, 104, 0, 1)
        assertEquals(66f, bottomAligned?.topPx)
        assertEquals(82f, bottomAligned?.bottomPx)
    }

    @Test
    fun rowTableRectClipsToViewportBands() {
        val m = rowTableMetrics()
        val above = m.gridRectToPx(90, 101, 0, 2)
        assertEquals(20f, above?.topPx)
        assertEquals(26f, above?.bottomPx)
        val below = m.gridRectToPx(102, 200, 0, 2)
        assertEquals(50f, below?.topPx)
        assertEquals(82f, below?.bottomPx)
        assertNull(m.gridRectToPx(104, 110, 0, 2))
        assertNull(m.gridRectToPx(100, 101, 5, 5))
    }

    @Test
    fun rowTableRectFollowsScrollBase() {
        val atBase = rowTableMetrics()
        assertEquals(26f, atBase.gridRectToPx(101, 102, 0, 1)?.topPx)
        assertEquals(50f, atBase.gridRectToPx(101, 102, 0, 1)?.bottomPx)
        // 视口顶行换成 101 后，同一行区间变成视口第 0 行，几何整体归到行表第 0 行（20..26）；
        // 快照行 100 已滚出视口，不能再换算。
        val scrolled = rowTableMetrics(visibleRowBase = 101)
        assertEquals(20f, scrolled.gridRectToPx(101, 102, 0, 1)?.topPx)
        assertEquals(26f, scrolled.gridRectToPx(101, 102, 0, 1)?.bottomPx)
        assertNull(scrolled.gridRectToPx(100, 101, 0, 1))
    }

    @Test
    fun rowTableRectOriginMapsBackToRow() {
        val m = rowTableMetrics()
        val midYs = listOf(23f, 38f, 58f, 74f)
        for (i in midYs.indices) {
            val row = 100 + i
            val rect = m.gridRectToPx(row, row + 1, 0, 2)!!
            assertEquals(row to 0, m.pxToGridCell(rect.leftPx, midYs[i]))
            val midY = (rect.topPx + rect.bottomPx) / 2f
            assertEquals(row to 1, m.pxToGridCell(rect.leftPx + 8f, midY))
        }
    }

    @Test
    fun rowTablePixelInRowGapOrOutsideIsNull() {
        val m = rowTableMetrics()
        assertNull(m.pxToGridCell(9f, 30f))
        assertNull(m.pxToGridCell(10f, 19f))
        assertNull(m.pxToGridCell(10f, 82f))
        assertNull(m.pxToGridCell(330f, 30f))
        assertEquals(100 to 39, m.pxToGridCell(329f, 23f))
        val gapped = metrics().copy(
            rowTopsPx = floatArrayOf(20f, 40f),
            rowHeightsPx = floatArrayOf(16f, 16f),
        )
        assertEquals(100 to 0, gapped.pxToGridCell(10f, 30f))
        assertEquals(101 to 0, gapped.pxToGridCell(10f, 45f))
        assertNull(gapped.pxToGridCell(10f, 37f))
    }

    @Test
    fun rowTablePathDoesNotRequireViewportRows() {
        val m = rowTableMetrics().copy(viewportRows = 0)
        val rect = m.gridRectToPx(101, 102, 0, 1)
        assertEquals(26f, rect?.topPx)
        assertEquals(50f, rect?.bottomPx)
        assertEquals(101 to 0, m.pxToGridCell(10f, 30f))
        assertNull(m.copy(cellWidthPx = 0f).gridRectToPx(101, 102, 0, 1))
        assertNull(m.copy(cellWidthPx = 0f).pxToGridCell(10f, 30f))
        assertNull(m.copy(viewportCols = 0).gridRectToPx(101, 102, 0, 1))
        assertNull(m.copy(viewportCols = 0).pxToGridCell(10f, 30f))
    }

    @Test
    fun rowTablePartialOrMismatchedArraysFallBackToEvenRows() {
        val cases = listOf(
            metrics().copy(rowTopsPx = floatArrayOf(20f, 26f, 50f, 66f)),
            metrics().copy(rowHeightsPx = floatArrayOf(6f, 24f, 16f, 16f)),
            metrics().copy(rowTopsPx = floatArrayOf(20f, 26f), rowHeightsPx = floatArrayOf(6f)),
            metrics().copy(rowTopsPx = floatArrayOf(), rowHeightsPx = floatArrayOf()),
        )
        for (m in cases) {
            assertEquals(36f, m.gridRectToPx(101, 103, 0, 2)?.topPx)
            assertEquals(68f, m.gridRectToPx(101, 103, 0, 2)?.bottomPx)
            assertEquals(102 to 3, m.pxToGridCell(34f, 52f))
        }
    }

    @Test
    fun rowTableArraysParticipateInEquality() {
        val a = metrics().copy(
            rowTopsPx = floatArrayOf(20f, 26f),
            rowHeightsPx = floatArrayOf(6f, 24f),
        )
        val b = metrics().copy(
            rowTopsPx = floatArrayOf(20f, 26f),
            rowHeightsPx = floatArrayOf(6f, 24f),
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a, a.copy(rowTopsPx = floatArrayOf(20f, 26f)))
        assertNotEquals(a, a.copy(rowTopsPx = floatArrayOf(20f, 27f)))
        assertNotEquals(a, a.copy(rowHeightsPx = floatArrayOf(6f, 25f)))
        assertNotEquals(a, metrics())
    }
}

