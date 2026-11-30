package com.eratw.port.android

/**
 * Mod 继任模式 UI（Wave 2F 自 SettingsActivity.kt 抽出）：三档模式选择、候选列表、结算确认与排队投递。
 *
 * 档位字面量的业务含义归 HeirSelectionBridge，本文件只做「原文 → 文案」映射与弹窗壳。
 */

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellAlertDialog
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellDialogActions
import com.eratw.port.android.ui.design.ShellPress
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellType


/**
 * 继任模式原文的三档字面量（UI 只负责「原文 → 文案」映射；业务判定（哪个算手动、什么时候结算）
 * 全归实现方，见 HeirSelectionBridge，宿主不解释其含义）。
 */
internal const val HEIR_MODE_MANUAL: String = "manual"

internal const val HEIR_MODE_ELDEST: String = "eldest"

internal const val HEIR_MODE_YOUNGEST: String = "youngest"


/**
 * 「家督继任」小节（task-160 / Lane HB；W2-2D 起按能力渲染）：实现继任能力的载体的玩家入口。
 *
 * 嵌在 [ModManageCard] 卡尾、**不**给 `SettingsScreen` 的 60+ 形参加参：数据面只读
 * [ModHeirFeed] 快照（会话 → 设置页的真值回写），点击只进 [ModHeirRequests] 队列
 * （设置页 → VM 线程页边界）。两侧都不持 host / session 引用——设置页与游戏不在同一线程。
 *
 * 显示口径：本局有活跃载体**支持继任能力**才渲染整块（名册由宿主在页边界按能力探测回写，
 * 设置页既不认包名也不扫清单——「有没有这个能力」是业务侧事实，盘上无从判断）；有载体但本局
 * 还没回写过快照时显示「尚未就绪」+ 破折号，而不是留白；是否允许手动指定由作者面自答
 * （快照的 manual），UI 不判断模式名。清除是破坏性动作，二次确认照 [ModSettingResetControl] 形制。
 */
@Composable
internal fun ModHeirSection(text: SettingsStrings) {
    val supported = remember { ModHeirFeed.supportedPackages() }
    if (supported.isEmpty()) return
    val context = LocalContext.current
    val snapshot = remember { ModHeirFeed.read() }
    // 本地选中态：初值 = 快照里的已指定；点候选只改高亮，按「指定」才入队。
    var chosenRaw by remember { mutableStateOf(snapshot?.pendingRaw) }
    var confirmingClear by remember { mutableStateOf(false) }
    val manual = snapshot?.manual == true
    ModHeirSummary(text, snapshot, chosenRaw)
    if (snapshot == null) {
        // 有载体但本局还没到过页边界：显式说「还没就绪」，不拿空列表冒充「没有候选」。
        Text(text.modHeirUnavailable, color = UiColors.TextMuted, style = ShellType.Label)
    } else {
        val packageId = snapshot.packageId
        if (!manual) {
            Text(text.modHeirManualOnlyHint, color = UiColors.TextMuted, style = ShellType.Label)
        }
        ModHeirCandidateList(text, snapshot.candidates, manual, chosenRaw) { chosenRaw = it }
        ModHeirActionRow(
            text = text,
            enabled = manual && chosenRaw != null,
            onChoose = { chosenRaw?.let { raw -> queueHeirChoose(context, text, packageId, raw) } },
            onClear = { confirmingClear = true },
        )
        if (confirmingClear) {
            ModHeirClearConfirm(
                text = text,
                onConfirm = {
                    confirmingClear = false
                    if (queueHeirClear(context, text, packageId)) chosenRaw = null
                },
                onDismiss = { confirmingClear = false },
            )
        }
    }
}


/** 小节摘要：标题 / 说明 / 当前规则行 / 已指定行（只读快照，读不到就显示破折号）。 */
@Composable
internal fun ModHeirSummary(text: SettingsStrings, snapshot: ModHeirSnapshot?, chosenRaw: Long?) {
    val modeLabel = when (snapshot?.mode) {
        HEIR_MODE_MANUAL -> text.modHeirModeManual
        HEIR_MODE_ELDEST -> text.modHeirModeEldest
        HEIR_MODE_YOUNGEST -> text.modHeirModeYoungest
        else -> text.modHeirModeUnknown
    }
    Text(
        text = text.modHeirSectionTitle,
        color = UiColors.Text,
        style = ShellType.Caption,
        modifier = Modifier.padding(top = 10.dp),
    )
    Text(text.modHeirHint, color = UiColors.TextMuted, style = ShellType.Label)
    Text(
        text = text.modHeirModeLine(text.modHeirModeLabel, modeLabel),
        color = UiColors.Text,
        style = ShellType.Caption,
        modifier = Modifier.padding(top = 2.dp),
    )
    Text(
        text = if (chosenRaw == null) {
            text.modHeirPendingNone
        } else {
            // 已指定行与候选行同口径：有名字就带名字，没名字回落 #raw（task-171）。
            val chosen = snapshot?.candidates?.firstOrNull { it.raw == chosenRaw }
            text.modHeirPending(heirCandidateLabel(text, chosenRaw, chosen))
        },
        color = if (chosenRaw == null) UiColors.TextMuted else UiColors.Text,
        style = ShellType.Caption,
    )
}


/**
 * 候选行文本（task-171）：有显示名 ⇒「名字（#id）」，缺名 ⇒ 只显示 `#id`。
 *
 * [candidate] 传 null 表示已指定的人已不在当前候选表里（如已退场但指定保留），同样回落 `#raw`；
 * 空串 / 纯空白名字视为缺名（作者面归一化会省掉空标题，这里再兜一层）。
 */
internal fun heirCandidateLabel(
    text: SettingsStrings,
    raw: Long,
    candidate: ModHeirCandidate?,
): String = text.modHeirCandidateLabel(candidate?.displayName, raw)


/** 候选列表：非 manual 规则只读（enabled = false），空列表显式说「本局没有可选继任者」。 */
@Composable
internal fun ModHeirCandidateList(
    text: SettingsStrings,
    candidates: List<ModHeirCandidate>,
    manual: Boolean,
    chosenRaw: Long?,
    onPick: (Long) -> Unit,
) {
    Text(
        text = text.modHeirCandidatesLabel,
        color = UiColors.Text,
        style = ShellType.Caption,
        modifier = Modifier.padding(top = 8.dp),
    )
    if (candidates.isEmpty()) {
        Text(text.modHeirNoCandidates, color = UiColors.TextMuted, style = ShellType.Label)
        return
    }
    for (candidate in candidates) {
        val label = heirCandidateLabel(text, candidate.raw, candidate)
        val pressSource = remember { MutableInteractionSource() }
        Text(
            text = label,
            color = if (candidate.raw == chosenRaw) UiColors.Accent else UiColors.Text,
            style = ShellType.Caption,
            modifier = Modifier
                .fillMaxWidth()
                // 候选是「一行一条的选项」：热区按行高撑到 44dp，按压压一档底色，
                // 非 manual（这一行只是读数）时既不可点也不染色。
                .heightIn(min = ShellSpace.RowMinHeight)
                .background(
                    if (manual) ShellPress.tint(pressSource, UiColors.Accent) else Color.Transparent,
                )
                .clickable(
                    enabled = manual,
                    interactionSource = pressSource,
                    indication = null,
                ) { onPick(candidate.raw) }
                .padding(vertical = 4.dp),
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
        )
    }
}


/** 操作行：指定 / 清除。两者都只入队，页边界才兑现；非 manual 或没选中时禁用。 */
@Composable
internal fun ModHeirActionRow(
    text: SettingsStrings,
    enabled: Boolean,
    onChoose: () -> Unit,
    onClear: () -> Unit,
) {
    Row(modifier = Modifier.padding(top = 4.dp)) {
        TextButton(onClick = onChoose, enabled = enabled, colors = ShellButton.text()) {
            Text(
                text = text.modHeirChooseButton,
                style = ShellType.Tab,
            )
        }
        TextButton(onClick = onClear, enabled = enabled, colors = ShellButton.text(UiColors.Warn)) {
            Text(
                text = text.modHeirClearButton,
                style = ShellType.Tab,
            )
        }
    }
}


/** 清除二次确认（破坏性：清除 = 交回当前继承规则自动选择，不是「这局没有继任者」）。 */
@Composable
internal fun ModHeirClearConfirm(text: SettingsStrings, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ShellAlertDialog(
        title = text.modHeirClearConfirmTitle,
        onDismissRequest = onDismiss,
        actions = ShellDialogActions(
            confirmLabel = text.modHeirClearConfirmOk,
            onConfirm = onConfirm,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = onDismiss,
        ),
    ) {
        Text(text = text.modHeirClearConfirmBody, color = EratwInk.text(), style = ShellType.Body)
    }
}


/**
 * 入队「指定」并给回执；[packageId] = 快照里那个提供继任能力的载体（设置页不写死包名）。
 * 入队被拒（非法 id / 非法包名）时静默，按钮下一帧按快照回真值。
 */
internal fun queueHeirChoose(context: Context, text: SettingsStrings, packageId: String, raw: Long) {
    if (ModHeirRequests.requestChoose(packageId, raw)) {
        Toast.makeText(context, text.modHeirChooseQueued, Toast.LENGTH_SHORT).show()
    }
}


/** 入队「清除」并给回执；返 true = 已入队（调用方据此清本地高亮）。 */
internal fun queueHeirClear(context: Context, text: SettingsStrings, packageId: String): Boolean {
    val queued = ModHeirRequests.requestClear(packageId)
    if (queued) Toast.makeText(context, text.modHeirClearQueued, Toast.LENGTH_SHORT).show()
    return queued
}
