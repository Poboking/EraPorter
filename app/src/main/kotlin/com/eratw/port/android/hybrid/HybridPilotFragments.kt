package com.eratw.port.android.hybrid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellProgress
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellStepper
import com.eratw.port.android.ui.design.ShellTag
import com.eratw.port.android.ui.design.ShellType

/** 试点片段统一内边距：贴着格线但不压字。 */
private val PILOT_PADDING = 8.dp

/** 片段内主行距（标签 / 读数 / 条之间）。 */
private val PILOT_GAP = 4.dp

/** 片段内紧凑行距（多仪表条之间、信息卡逐行之间）。 */
private val PILOT_GAP_TIGHT = 2.dp

/** 按钮之间的横向间距。 */
private val PILOT_BUTTON_GAP = 8.dp

/** 徽标与其明细之间的横向间距。 */
private val PILOT_BADGE_GAP = 8.dp

/**
 * 状态栏试点：属性名 + 数值 + 主比例条，尾随 [HybridFragmentPayload.StatusBar.extraItems]。
 *
 * 主条之后的多仪表（体力 / 气力 / 酒气 / 精神）按等分列紧凑排一行：每列是「标签 + 读数」一行
 * 加一条细比例条。等分列用 Row 的 weight 而不是 FlowRow —— 状态带的高度通常只有一两格，
 * 必须保证各仪表横排在同一行，不能折行把主条挤出可见区（溢出会被 slot 裁掉）。
 */
@Composable
fun HybridStatusBarFragment(payload: HybridFragmentPayload.StatusBar) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PILOT_PADDING),
        verticalArrangement = Arrangement.spacedBy(PILOT_GAP),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = payload.title,
                color = EratwInk.textDim(),
                style = ShellType.Label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = payload.value,
                color = EratwInk.text(),
                style = ShellType.Body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ShellProgress(accent = EratwInk.accent(), progress = payload.progress)
        if (payload.extraItems.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PILOT_BUTTON_GAP),
            ) {
                for (item in payload.extraItems) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(PILOT_GAP_TIGHT),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = item.label,
                                color = EratwInk.textDim(),
                                style = ShellType.Label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = item.current.toString() + "/" + item.max.toString(),
                                color = EratwInk.textMuted(),
                                style = ShellType.Label,
                                maxLines = 1,
                            )
                        }
                        ShellProgress(accent = EratwInk.warn(), progress = item.progress)
                    }
                }
            }
        }
    }
}

/**
 * 步进器试点：标签 + 当前值 + 减/加双键。
 *
 * 点击不自己改本地状态：两键各自把原版按钮真值交给 [onSubmit]，由原版提交链决定新值，
 * 覆盖层只做显示（单一真值源，避免壳层与引擎各记一份）。
 */
@Composable
fun HybridStepperFragment(payload: HybridFragmentPayload.Stepper, onSubmit: (String) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PILOT_PADDING),
        verticalArrangement = Arrangement.spacedBy(PILOT_GAP),
    ) {
        Text(
            text = payload.label,
            color = EratwInk.textDim(),
            style = ShellType.Label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (payload.max > 0) {
            ShellProgress(
                accent = EratwInk.accent(),
                progress = payload.value.toFloat() / payload.max.toFloat(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (payload.max > 0) {
                    payload.value.toString() + " / " + payload.max.toString()
                } else {
                    payload.value.toString()
                },
                color = EratwInk.text(),
                style = ShellType.Body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ShellStepper(
                value = payload.value,
                min = payload.min,
                max = payload.max,
                onChange = { next ->
                    when {
                        next < payload.value && payload.decreaseToken.isNotBlank() ->
                            onSubmit(payload.decreaseToken)
                        next > payload.value && payload.increaseToken.isNotBlank() ->
                            onSubmit(payload.increaseToken)
                    }
                },
            )
        }
    }
}

/**
 * 按钮组试点：可选分组标题 + 多行流式排布；主行动实心、次行动描边。
 *
 * 用 [FlowRow] 而不是单个 Row：原版 SHOW_SHOP / SHOW_USERCOM 一屏常有 8–20 颗按钮，
 * 单行放不下会被 slot 直接裁掉（等于丢功能），折行至少让玩家看见并点到。
 * 点击仍然只提交原版按钮真值，覆盖层不执行任何游戏逻辑。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HybridButtonGroupFragment(payload: HybridFragmentPayload.ButtonGroup, onSubmit: (String) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PILOT_PADDING),
        verticalArrangement = Arrangement.spacedBy(PILOT_GAP),
    ) {
        if (payload.heading.isNotBlank()) {
            Text(
                text = payload.heading,
                color = EratwInk.textDim(),
                style = ShellType.Section,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(PILOT_BUTTON_GAP),
        ) {
            for (button in payload.buttons) {
                if (button.primary) {
                    Button(
                        onClick = { onSubmit(button.token) },
                        colors = ShellButton.filled(),
                        modifier = Modifier.heightIn(min = ShellSpace.RowMinHeight),
                    ) {
                        Text(text = button.label, style = ShellType.Label, maxLines = 1)
                    }
                } else {
                    OutlinedButton(
                        onClick = { onSubmit(button.token) },
                        colors = ShellButton.outlined(),
                        border = ShellButton.border(),
                        modifier = Modifier.heightIn(min = ShellSpace.RowMinHeight),
                    ) {
                        Text(text = button.label, style = ShellType.Label, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** 信息卡试点：只读文本块（不接点击，也不抢焦点）。 */
@Composable
fun HybridInfoCardFragment(payload: HybridFragmentPayload.InfoCard) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PILOT_PADDING),
        verticalArrangement = Arrangement.spacedBy(PILOT_GAP_TIGHT),
    ) {
        Text(text = payload.title, color = EratwInk.text(), style = ShellType.Body, maxLines = 1)
        for (line in payload.lines) {
            Text(
                text = line,
                color = EratwInk.textDim(),
                style = ShellType.Label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 装饰徽标试点：透明层上的一枚小签（DECOR + FORWARD）。
 *
 * 刻意**不用** ShellSurfaceCard：卡片会铺自己的底色，而 DECOR 层必须让下面的原版像素透上来
 * （它只是给现有行加个视觉锚点，不是一块独立面板）。因此这里只有 ShellTag 加可选明细文本，
 * 整块零 clickable、零 pointerInput，点下去照旧落到原版按钮层。
 *
 * 文本全部取自原版屏内文本（由片段载荷带入），不在这里内联任何新玩家可见文案。
 */
@Composable
fun HybridDecorBadgeFragment(payload: HybridFragmentPayload.DecorBadge) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(PILOT_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PILOT_BADGE_GAP),
    ) {
        ShellTag(text = payload.label)
        if (payload.detail.isNotBlank()) {
            Text(
                text = payload.detail,
                color = EratwInk.textMuted(),
                style = ShellType.Label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
