package com.eratw.port.android.hybrid

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.render.frame.LayerKind
import kotlin.math.roundToInt

/**
 * 混合覆盖层在壳层上的**唯一装配入口**（铁律 11，HYBRID-REFACTOR-1 收口）。
 *
 * 横屏 [com.eratw.port.android.ShellUi] 与竖屏 PortraitShellContent 都只调本函数，不许各自
 * 再拼一份「放哪、多大、什么条件下出现」—— 两处逐字复制过一次，Z 序与尺寸口径立刻漂成两份。
 * 覆盖层的摆放全在这里定：本节点铺满所在 Box，父布局只负责把它声明在被覆盖的控制台之后。
 *
 * 关态零成本：[HybridOverlayHost] 第一行就 return，一个 Compose 节点都不建（不必再加 if 包一层，
 * 那会把「关态判据」复制成壳层里的第二份真值源）。
 *
 * @param state 本帧覆盖层状态（关态自带短路）
 * @param onHybridSubmit 覆盖层按钮/输入提交回调（门禁收口在 HybridOverlaySubmitter）
 */
@Composable
fun HybridOverlaySlot(
    state: HybridOverlayState,
    onHybridSubmit: (String) -> Unit,
) {
    HybridOverlayHost(
        state = state,
        onHybridSubmit = onHybridSubmit,
        modifier = Modifier.fillMaxSize(),
    )
}

/**
 * 混合覆盖层宿主（HYBRID-UI-1）：把 [HybridOverlayState] 里的片段按坐标桥精确叠到控制台上。
 *
 * **本函数是内部实现**：壳层只认 [HybridOverlaySlot]，避免装配口径在多处复刻。
 *
 * 四条硬约束：
 * 1. 关态零节点：enabled=false 或 slots 为空时在第一个 return 返回，不建 Box、不建子节点；
 * 2. 不透字（J4）：BASE / PANEL 先铺一块**不透明**面板色，再裁到自己的矩形，覆盖区域绝不
 *    透出下面的原版像素文字；DECOR 是装饰层，**不铺底色**，只把内容画在原版像素之上；
 * 3. 层序固定 BASE → PANEL → DECOR：绘制序由 [HybridOverlayState.placedSlots] 给（按层稳定
 *    排序），本文件不再自己排；
 * 4. 触摸一律不拦：生产命中唯一闸门是 CanvasConsoleView.fragmentHitInterceptor →
 *    [HybridRenderController.interceptHit] → FragmentHitGate。本宿主**不装任何 pointerInput**
 *    （此前那颗 blanket detectTapGestures 会在 DOWN 相就把事件吃掉，让下层的历史滑动 /
 *    长按全部失效，2026-10-24 真机判例）。
 *
 * 像素到 dp 只在本文件换算一次；布局用 IntOffset，避免 Dp 取整把细格宽越叠越偏。
 *
 * @param state 本帧覆盖层状态
 * @param onHybridSubmit 覆盖层内的提交回调
 * @param modifier 铺满所在容器的修饰符
 */
@Composable
private fun HybridOverlayHost(
    state: HybridOverlayState,
    onHybridSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.enabled || state.slots.isEmpty() || state.metrics == null) return
    val placed = state.placedSlots()
    if (placed.isEmpty()) return
    val density = LocalDensity.current
    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        placed.forEach { item ->
            // 稳定 key = 槽位 id + 层：同一片段在 PANEL 与 DECOR 各出一块时节点不互相顶掉，
            // 滚动/重排也只按身份复用，payload 与命中区不会错位到别的槽位上。
            key(item.slot.id + "|" + item.slot.layer) {
                val rect = item.rect
                val width = with(density) { (rect.rightPx - rect.leftPx).coerceAtLeast(1f).toDp() }
                val height = with(density) { (rect.bottomPx - rect.topPx).coerceAtLeast(1f).toDp() }
                Box(
                    modifier = Modifier
                        .offset { IntOffset(rect.leftPx.roundToInt(), rect.topPx.roundToInt()) }
                        .size(width, height)
                        .clipToBounds()
                        .then(paintModifierOf(item.slot.layer)),
                ) {
                    HybridFragmentContent(item.slot, onHybridSubmit)
                }
            }
        }
    }
}

/**
 * 该层的铺底修饰符：BASE / PANEL 不透明遮盖，DECOR 只有裁剪（透明压字，点透传到原版）。
 *
 * @param layer 槽位所属层。
 * @return 该层的铺底修饰符。
 */
private fun paintModifierOf(layer: LayerKind): Modifier = when (layer) {
    LayerKind.BASE, LayerKind.PANEL -> Modifier.background(EratwInk.panel())
    LayerKind.DECOR -> Modifier
}

/** 按载荷分派到试点片段；载荷是密封接口，新增类型会在编译期逼掉这里的 when。 */
@Composable
private fun HybridFragmentContent(slot: HybridFragmentSlot, onSubmit: (String) -> Unit) {
    when (val payload = slot.payload) {
        is HybridFragmentPayload.StatusBar -> HybridStatusBarFragment(payload)
        is HybridFragmentPayload.Stepper -> HybridStepperFragment(payload, onSubmit)
        is HybridFragmentPayload.ButtonGroup -> HybridButtonGroupFragment(payload, onSubmit)
        is HybridFragmentPayload.InfoCard -> HybridInfoCardFragment(payload)
        is HybridFragmentPayload.DecorBadge -> HybridDecorBadgeFragment(payload)
    }
}
