package com.eratw.port.android.hybrid

import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.canvas.GridPxRect
import com.eratw.port.render.frame.LayerKind

/**
 * 一个覆盖片段在控制台里的布局锚点（HYBRID-UI-1）。
 *
 * 行区间是**快照行**（与 ConsoleGridMetrics 同口径，含历史滚动偏移），右端开区间：
 * rowStart 含、rowEnd 不含；列同理。真正落像素由 [ConsoleGridMetrics.gridRectToPx]
 * 负责，滚动与裁剪语义全在那一处，本类不重复实现。
 *
 * @param swallowHit true = 这一块由覆盖层消费触摸（不再落到原版 ButtonLayer）；false = 穿透。
 * @param layer 这一段属于哪一层；绘制与命中都按 BASE → PANEL → DECOR 叠。缺省 PANEL 保证
 *   旧调用点（含既有单测）零改动，且不会被误当成「底图整块」去做视口归一。
 */
data class HybridFragmentSlot(
    val id: String,
    val rowStart: Int,
    val rowEnd: Int,
    val colStart: Int,
    val colEnd: Int,
    val swallowHit: Boolean,
    val payload: HybridFragmentPayload,
    val layer: LayerKind = LayerKind.PANEL,
)

/** 覆盖片段的内容载荷：只有数据，没有行为；绘制由 HybridPilotFragments 决定。 */
sealed interface HybridFragmentPayload {

    /** 状态栏：属性名 + 数值 + 比例条（0..1）；[extraItems] 放同一状态带里的其余仪表。 */
    data class StatusBar(
        val title: String,
        val value: String,
        val progress: Float,
        val extraItems: List<HybridGaugeSpec> = emptyList(),
    ) : HybridFragmentPayload

    /** 步进器：标签 + 当前值 + 上下限；两键各自携带提交给原版的按钮真值。 */
    data class Stepper(
        val label: String,
        val value: Int,
        val min: Int,
        val max: Int,
        val decreaseToken: String,
        val increaseToken: String,
    ) : HybridFragmentPayload

    /** 按钮组：每颗按钮携带提交给原版的按钮真值；[heading] 非空时作为分组标题。 */
    data class ButtonGroup(
        val buttons: List<HybridButtonSpec>,
        val heading: String = "",
    ) : HybridFragmentPayload

    /** 信息卡：标题 + 若干行只读文本。 */
    data class InfoCard(
        val title: String,
        val lines: List<String>,
    ) : HybridFragmentPayload

    /** 装饰徽标：透明层上的一个小签（不吞触摸、不铺底色；label 取自原版屏内文本）。 */
    data class DecorBadge(
        val label: String,
        val detail: String = "",
    ) : HybridFragmentPayload
}

/**
 * 状态带里的一条仪表读数（一行多仪表时用）。
 *
 * @param label 读数标签（如「体力」「TSP」）
 * @param current 当前值
 * @param max 上限值（分母）
 */
data class HybridGaugeSpec(
    val label: String,
    val current: Int,
    val max: Int,
) {

    /** 比例条用的 0..1 读数；上限非正时按 0 处理（不画满格假象）。 */
    val progress: Float
        get() = if (max > 0) (current.toFloat() / max.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * 按钮组的单颗按钮。
 *
 * @param token 提交给原版按钮链的真值（与 ButtonLayer 的按钮文本一致）
 * @param primary 是否主行动（实心）；false = 描边次行动
 */
data class HybridButtonSpec(
    val token: String,
    val label: String,
    val primary: Boolean = false,
)

/** 已按当前度量换算成像素盒的片段；[rect] 已随滚动裁剪到视口内。 */
data class HybridPlacedSlot(
    val slot: HybridFragmentSlot,
    val rect: GridPxRect,
)

/**
 * 覆盖层的完整 UI 态：总开关 + 一份只读度量快照 + 片段列表。
 *
 * 纯不可变：宿主只在主线程整体替换，Compose 侧直接以它做重组键。
 * [OFF] 是关态唯一取值——enabled=false、无度量、无片段，宿主据此一次返回。
 */
data class HybridOverlayState(
    val enabled: Boolean,
    val metrics: ConsoleGridMetrics?,
    val slots: List<HybridFragmentSlot>,
) {

    /**
     * 经度量换算后仍落在视口内的片段，按层序 **BASE → PANEL → DECOR** 稳定排序。
     *
     * 稳定排序是硬口径：同层内保持调用方给的声明顺序（后声明的画在上面），只有跨层才换序；
     * 若改用不稳定排序，同层两块的绘制序会随实现漂移，像素级交叉校验就失去意义。
     */
    fun placedSlots(): List<HybridPlacedSlot> {
        val m = metrics
        return if (!enabled || m == null || slots.isEmpty()) {
            emptyList()
        } else {
            slots.sortedBy { it.layer.ordinal }.mapNotNull { slot ->
                m.gridRectToPx(slot.rowStart, slot.rowEnd, slot.colStart, slot.colEnd)
                    ?.let { HybridPlacedSlot(slot, it) }
            }
        }
    }

    /**
     * 像素点是否被某个要求吞触摸的片段消费。
     *
     * **仅供单测与像素级交叉校验**：生产命中唯一闸门是
     * `CanvasConsoleView.fragmentHitInterceptor → HybridRenderController.interceptHit →
     * FragmentHitGate`（层序、四键仲裁、FORWARD 逐层下探都在那一处）。本函数的「取最上面那块」
     * 只够回答「这个点落在谁的矩形里」，不表达 FORWARD 下探与四键优先级，别把它当生产判据。
     *
     * 自顶向下判定（DECOR → PANEL → BASE），与绘制顺序一致；落在空白处或仅 FORWARD 片段上
     * 一律返回 false，由原版 tap 链继续处理。
     */
    fun swallowsHit(xPx: Float, yPx: Float): Boolean {
        val placed = placedSlots()
        for (i in placed.indices.reversed()) {
            val p = placed[i]
            if (!p.rect.contains(xPx, yPx)) continue
            return p.slot.swallowHit
        }
        return false
    }

    /** 关态唯一取值：宿主拿到它时不创建任何 Compose 节点。 */
    companion object {
        val OFF: HybridOverlayState = HybridOverlayState(
            enabled = false,
            metrics = null,
            slots = emptyList(),
        )
    }
}

/** 半开区间命中判定：右/下边界不算（与 gridRectToPx 的右开口径一致）。 */
internal fun GridPxRect.contains(xPx: Float, yPx: Float): Boolean =
    xPx >= leftPx && xPx < rightPx && yPx >= topPx && yPx < bottomPx
