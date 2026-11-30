package com.eratw.port.render.canvas

import kotlin.math.floor

/**
 * 画布像素矩形（原点 = [CanvasConsoleView] 左上角，单位 px）。
 *
 * 只描述「格区间 → 屏幕盒子」的几何结果，不含任何 Android 类型，纯 JVM 可测。
 */
data class GridPxRect(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float,
)

/**
 * 控制台网格的一帧只读度量快照（HYBRID-UI-1 坐标桥）。
 *
 * 它是 **原版绘制链的旁路读数**：只从 [CanvasConsoleView] 现成的字段取值，不参与
 * 排字、折行、命中与绘制。覆盖层按这份快照把「快照行 / 列」映射成像素盒，从而在任何
 * 滚动位置都与原版文字逐格对齐。
 *
 * @property contentLeftPx 正文（第 0 列）左沿的客户区像素 x，含左右留白与内缩
 * @property contentTopPx 正文首行顶沿的客户区像素 y（= View 的 paddingTop）
 * @property cellWidthPx 单个半角格的像素宽
 * @property lineHeightPx 单行像素高
 * @property visibleRowBase 当前视口顶行对应的快照行下标（跟随原版滚动）
 * @property viewportRows 视口可容纳的行数（实时值，不是构造期值）
 * @property viewportCols 视口可容纳的半角格列数
 * @property rowTopsPx 逐行像素顶（下标 = 视口相对行，值 = 画布坐标 y）；null = 没有行表，
 *   坐标桥走等距公式。装有逐行像素表时它与 [rowHeightsPx] 一起表达「底对齐 + 纯图行压缩」
 *   之后的真实行盒，与绘制像素 100% 对齐
 * @property rowHeightsPx 逐行像素高（与 [rowTopsPx] 同下标）
 */
data class ConsoleGridMetrics(
    val contentLeftPx: Float,
    val contentTopPx: Float,
    val cellWidthPx: Float,
    val lineHeightPx: Float,
    val visibleRowBase: Int,
    val viewportRows: Int,
    val viewportCols: Int,
    val rowTopsPx: FloatArray? = null,
    val rowHeightsPx: FloatArray? = null,
) {

    /**
     * 逐行像素表的可用视图：两表都非空且等长才算有。
     *
     * 不可用（没注入 / 只有一张 / 长度不等 / 空表）时一律返回 null，调用方据此退回
     * 等距顶对齐公式——老行为逐字节不变。
     */
    private val rowSpanTable: RowSpanTable?
        get() {
            val tops = rowTopsPx ?: return null
            val heights = rowHeightsPx ?: return null
            if (tops.isEmpty() || tops.size != heights.size) return null
            return RowSpanTable(tops, heights)
        }

    /** 逐行像素顶 / 高的成对视图（同下标一一对应，且已校验等长非空）。 */
    private class RowSpanTable(val tops: FloatArray, val heights: FloatArray)

    /**
     * 把快照行/列区间换算成画布像素盒。
     *
     * 行区间按 [visibleRowBase] 平移后裁剪到视口：完全滚出视口返回 null，部分滚出时
     * 只保留可见那一段（调用方据此裁掉越界部分，而不是把整块丢掉）。列区间同样裁剪到
     * 0 到 [viewportCols] 之间。
     *
     * 有逐行像素表时逐行取真实行盒（顶 = 首行行顶，底 = 末行行顶 + 末行行高），因此
     * 底对齐与纯图行压缩都 100% 像素对齐；没有行表时沿用等距公式。
     *
     * @param rowStart 起始快照行（含）
     * @param rowEnd 结束快照行（不含）
     * @param colStart 起始半角格列（含）
     * @param colEnd 结束半角格列（不含）
     */
    fun gridRectToPx(rowStart: Int, rowEnd: Int, colStart: Int, colEnd: Int): GridPxRect? {
        val table = rowSpanTable
        return if (table != null) {
            rowTableRect(table, rowStart, rowEnd, colStart, colEnd)
        } else {
            evenRowRect(rowStart, rowEnd, colStart, colEnd)
        }
    }

    /** 等距路径（老公式逐字保留）：顶对齐、逐行等高的行盒。 */
    private fun evenRowRect(rowStart: Int, rowEnd: Int, colStart: Int, colEnd: Int): GridPxRect? {
        val usable = cellWidthPx > 0f && lineHeightPx > 0f && viewportRows > 0 && viewportCols > 0
        if (!usable) return null
        val viewportBottom = visibleRowBase + viewportRows
        val rowTop = maxOf(rowStart, visibleRowBase)
        val rowBottom = minOf(rowEnd, viewportBottom)
        val colLeft = maxOf(colStart, 0)
        val colRight = minOf(colEnd, viewportCols)
        return if (rowBottom <= rowTop || colRight <= colLeft) {
            null
        } else {
            GridPxRect(
                leftPx = contentLeftPx + colLeft * cellWidthPx,
                topPx = contentTopPx + (rowTop - visibleRowBase) * lineHeightPx,
                rightPx = contentLeftPx + colRight * cellWidthPx,
                bottomPx = contentTopPx + (rowBottom - visibleRowBase) * lineHeightPx,
            )
        }
    }

    /** 行表路径：行盒逐行取真实像素顶 / 高，列仍按等宽格；全表外返回 null。 */
    private fun rowTableRect(
        table: RowSpanTable,
        rowStart: Int,
        rowEnd: Int,
        colStart: Int,
        colEnd: Int,
    ): GridPxRect? {
        val colLeft = maxOf(colStart, 0)
        val colRight = minOf(colEnd, viewportCols)
        val rowTop = maxOf(rowStart, visibleRowBase)
        val rowBottom = minOf(rowEnd, visibleRowBase + table.tops.size)
        val usable = cellWidthPx > 0f && viewportCols > 0 && rowBottom > rowTop && colRight > colLeft
        return if (!usable) {
            null
        } else {
            val idxStart = rowTop - visibleRowBase
            val idxLast = rowBottom - visibleRowBase - 1
            GridPxRect(
                leftPx = contentLeftPx + colLeft * cellWidthPx,
                topPx = table.tops[idxStart],
                rightPx = contentLeftPx + colRight * cellWidthPx,
                bottomPx = table.tops[idxLast] + table.heights[idxLast],
            )
        }
    }

    /**
     * 客户区像素坐标反算快照格坐标，返回快照行与列。
     *
     * 落在正文左/上沿之外、或落在视口右/下沿之外一律返回 null（不夹到边界：命中闸要能
     * 区分「点在格上」与「点在留白/余量里」）。列按 [cellWidthPx] 取整，行按
     * [lineHeightPx] 取整后再加 [visibleRowBase]。
     *
     * 有逐行像素表时按真实行盒逐行定位（行高不等也准），没有行表时沿用等距公式。
     */
    fun pxToGridCell(xPx: Float, yPx: Float): Pair<Int, Int>? {
        val table = rowSpanTable
        return if (table != null) {
            rowTableCell(table, xPx, yPx)
        } else {
            evenRowCell(xPx, yPx)
        }
    }

    /** 等距路径（老公式逐字保留）：按等行高直接取整。 */
    private fun evenRowCell(xPx: Float, yPx: Float): Pair<Int, Int>? {
        val usable = cellWidthPx > 0f && lineHeightPx > 0f && viewportRows > 0 && viewportCols > 0
        if (!usable) return null
        val col = floor((xPx - contentLeftPx) / cellWidthPx).toInt()
        val rowInViewport = floor((yPx - contentTopPx) / lineHeightPx).toInt()
        val inside = col >= 0 && rowInViewport >= 0 && col < viewportCols && rowInViewport < viewportRows
        return if (inside) (visibleRowBase + rowInViewport) to col else null
    }

    /** 行表路径：在真实行盒里定位命中的那一行；落在所有行盒外返回 null。 */
    private fun rowTableCell(table: RowSpanTable, xPx: Float, yPx: Float): Pair<Int, Int>? {
        val col = floor((xPx - contentLeftPx) / cellWidthPx).toInt()
        val usable = cellWidthPx > 0f && viewportCols > 0 && col >= 0 && col < viewportCols
        if (!usable) return null
        val index = table.tops.indices.firstOrNull { row ->
            yPx >= table.tops[row] && yPx < table.tops[row] + table.heights[row]
        }
        return index?.let { (visibleRowBase + it) to col }
    }

    /**
     * 值相等判定：逐行像素表按内容比较（FloatArray 的默认引用比较会让脏检测永远判「变了」）。
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConsoleGridMetrics) return false
        return contentLeftPx == other.contentLeftPx &&
            contentTopPx == other.contentTopPx &&
            cellWidthPx == other.cellWidthPx &&
            lineHeightPx == other.lineHeightPx &&
            visibleRowBase == other.visibleRowBase &&
            viewportRows == other.viewportRows &&
            viewportCols == other.viewportCols &&
            rowTopsPx.contentEquals(other.rowTopsPx) &&
            rowHeightsPx.contentEquals(other.rowHeightsPx)
    }

    /** 与 [equals] 同口径的哈希：逐行像素表按内容取哈希。 */
    override fun hashCode(): Int {
        var result = contentLeftPx.hashCode()
        result = 31 * result + contentTopPx.hashCode()
        result = 31 * result + cellWidthPx.hashCode()
        result = 31 * result + lineHeightPx.hashCode()
        result = 31 * result + visibleRowBase
        result = 31 * result + viewportRows
        result = 31 * result + viewportCols
        result = 31 * result + (rowTopsPx?.contentHashCode() ?: 0)
        result = 31 * result + (rowHeightsPx?.contentHashCode() ?: 0)
        return result
    }
}
