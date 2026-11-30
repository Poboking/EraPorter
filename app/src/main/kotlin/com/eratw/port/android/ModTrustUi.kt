package com.eratw.port.android

/**
 * 第三方代码包信任 UI（Wave 2F 自 SettingsActivity.kt 抽出）：信任确认 / 撤销弹窗与行视图。
 *
 * 信任态落盘归 ModTrustStore；确认撤销成功后经 onTrustChanged 通知屏体刷新只读概览。
 */

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellAlertDialog
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellDialogActions
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.platform.storage.GameStorage

/**
 * 「第三方代码包」信任卡（ADR-013 D3 / task-153 S4b）：每个 code 下有 .mod 产物的包一行。
 *
 * 数据面 = [ModTrustStore]（`.trusted` 标记与 `.off` 同构），状态 = [ModTrustBoard]，全在卡内
 * `remember`，不加 `SettingsScreen` 的 60+ 形参。首次信任先弹诚实二次确认（同进程 / 无沙箱 /
 * 等同自行安装的应用内代码），取消不写盘；撤销同样先二次确认（task-165：撤销是安全面动作，
 * 点了行内按钮只进弹窗），确认后才删标记、下次装载回 NeedsTrust。落盘成功经 [onTrustChanged]
 * 通知宿主，让同页只读概览卡重扫（信任态即时翻转）。
 */
@Composable
internal fun ModTrustCard(text: SettingsStrings, onTrustChanged: () -> Unit) {
    val context = LocalContext.current
    val rt2Dir = remember { ModEnablement.rt2Dir(GameStorage(context).gameRoot()) }
    val board = remember(rt2Dir) { ModTrustBoard(rt2Dir) }
    var rows by remember(board) { mutableStateOf(board.scan()) }
    var pending by remember(board) { mutableStateOf<String?>(null) }
    // 待撤销包：非 null 才弹撤销二次确认；确认前不碰盘面。
    var revokeTarget by remember(board) { mutableStateOf<String?>(null) }
    SettingsCard {
        SectionTitle(text.modTrustTitle)
        Text(text.modTrustHint, color = UiColors.TextMuted, style = ShellType.Label)
        Text(
            text = text.modTrustHonestNote,
            color = UiColors.Warn,
            style = ShellType.Label,
            modifier = Modifier.padding(top = 2.dp),
        )
        if (rows.isEmpty()) {
            Text(text.modTrustEmpty, color = UiColors.TextMuted, style = ShellType.Caption)
        }
        for (row in rows) {
            ModTrustRowView(
                text = text,
                row = row,
                onRequestTrust = {
                    board.requestTrust(row.packageId)
                    pending = board.pendingTrustPackageId
                },
                onRevoke = { revokeTarget = row.packageId },
            )
        }
    }
    ModTrustConfirmHost(
        text = text,
        target = pending,
        onCancel = {
            board.cancelTrust()
            pending = board.pendingTrustPackageId
        },
    ) { packageId ->
        val written = board.confirmTrust()
        rows = board.rows
        pending = board.pendingTrustPackageId
        if (written) onTrustChanged()
        modTrustFailureCopy(text, written, board.lastBlockedReason)
    }
    ModTrustRevokeConfirmHost(
        text = text,
        target = revokeTarget,
        onDismiss = { revokeTarget = null },
    ) { packageId2 ->
        val removed = board.revoke(packageId2)
        rows = board.rows
        if (removed) onTrustChanged()
        modTrustFailureCopy(text, removed, board.lastBlockedReason)
    }
}


/**
 * 首次信任的二次确认宿主（task-165 拆出）：[target] 非 null 时弹确认框，确认后回调 [onConfirm]。
 *
 * 与 [ModTrustRevokeConfirmHost] 同形——拆出来是为让 [ModTrustCard] 本体守住 detekt 的
 * `LongMethod` 阈值（60 行）；[onConfirm] 返回 null = 标记写成，否则返回失败上屏文案（含身份
 * 侧车坏档这种「补信任没用」的受控失败原因，见 [modTrustFailureCopy]）。
 */
@Composable
internal fun ModTrustConfirmHost(
    text: SettingsStrings,
    target: String?,
    onCancel: () -> Unit,
    onConfirm: (String) -> String?,
) {
    val packageId = target ?: return
    val context = LocalContext.current
    ModTrustConfirmDialog(text = text, packageId = packageId, onCancel = onCancel) {
        showModTrustToast(context, text.modTrustGranted(packageId), onConfirm(packageId))
    }
}


/** 单行读数：包名 + 产物数 + 信任态 + 对应的信任 / 撤销按钮。 */
@Composable
internal fun ModTrustRowView(
    text: SettingsStrings,
    row: ModTrustRow,
    onRequestTrust: () -> Unit,
    onRevoke: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(modTrustRowReadout(text, row), color = UiColors.Text, style = ShellType.Tab)
            Text(
                text = modTrustRowStateLabel(text, row),
                color = if (row.trusted) UiColors.Accent else UiColors.Warn,
                style = ShellType.Label,
            )
        }
        // 身份坏档（侧车损坏）：信任 / 撤销两个方向都不能写盘，不给按钮；状态行已说明只能重新导入。
        if (row.blockedReason == null) {
            if (row.trusted) {
                TextButton(onClick = onRevoke, colors = ShellButton.text(UiColors.Warn)) {
                    Text(text.modTrustRevokeButton, style = ShellType.Tab)
                }
            } else {
                TextButton(onClick = onRequestTrust, colors = ShellButton.text(UiColors.Accent)) {
                    Text(text.modTrustGrantButton, style = ShellType.Tab)
                }
            }
        }
    }
}


/** 二次信任确认：正文如实说明风险（同进程 / 无沙箱 / 等同自行安装），不许淡化。 */
@Composable
internal fun ModTrustConfirmDialog(
    text: SettingsStrings,
    packageId: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    ShellAlertDialog(
        title = text.modTrustConfirmTitle,
        onDismissRequest = onCancel,
        actions = ShellDialogActions(
            confirmLabel = text.modTrustConfirmOk,
            onConfirm = onConfirm,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = onCancel,
        ),
    ) {
        Text(text = text.modTrustConfirmBody(packageId), color = EratwInk.text(), style = ShellType.Body)
    }
}


/**
 * 撤销信任的二次确认宿主（task-165）：[target] 非 null 时弹确认框，确认后才走 [onRevoke]。
 *
 * 拆成独立 composable 而不是塞进 [ModTrustCard]：信任卡本体已贴近 detekt 的 LongMethod 阈值，
 * 这里同时承接「撤销落盘后的 toast」；[onRevoke] 返回 null = 标记删成，否则返回失败上屏文案
 * （身份侧车坏档时是「身份信息损坏」，其余是「没能更新信任记录」）。
 */
@Composable
internal fun ModTrustRevokeConfirmHost(
    text: SettingsStrings,
    target: String?,
    onDismiss: () -> Unit,
    onRevoke: (String) -> String?,
) {
    val packageId = target ?: return
    val context = LocalContext.current
    ModTrustRevokeConfirmDialog(
        text = text,
        packageId = packageId,
        onCancel = onDismiss,
        onConfirm = {
            val failure = onRevoke(packageId)
            onDismiss()
            showModTrustToast(context, text.modTrustRevoked(packageId), failure)
        },
    )
}


/** 撤销信任二次确认：正文如实说明删标记、下次装载回待确认、本局代码不中途卸载。 */
@Composable
internal fun ModTrustRevokeConfirmDialog(
    text: SettingsStrings,
    packageId: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    ShellAlertDialog(
        title = text.modTrustRevokeConfirmTitle,
        onDismissRequest = onCancel,
        actions = ShellDialogActions(
            confirmLabel = text.modTrustRevokeConfirmOk,
            onConfirm = onConfirm,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = onCancel,
        ),
    ) {
        Text(
            text = text.modTrustRevokeConfirmBody(packageId),
            color = EratwInk.text(),
            style = ShellType.Body,
        )
    }
}


/**
 * 信任 / 撤销落盘失败时的上屏文案：身份侧车坏了要说「身份信息损坏（补信任也没用）」；
 * 其余失败（非法包名 / 无产物 / 写盘失败）仍走「没能更新信任记录」。
 *
 * 只有 [TrustMarkerBlockReason.IDENTITY_CORRUPT] 才把玩家指向「重新导入」——包名形态非法是内部
 * 契约问题，给玩家看「身份损坏」会指错修复动作。null = 落盘成功，调用方按寒暄文案上屏。
 */
internal fun modTrustFailureCopy(
    text: SettingsStrings,
    written: Boolean,
    blocked: TrustMarkerBlockReason?,
): String? = when {
    written -> null
    blocked == TrustMarkerBlockReason.IDENTITY_CORRUPT -> text.modCodeStateCorrupt
    else -> text.modTrustWriteFailed
}


/** 信任 / 撤销落盘后的 toast：成功用寒暄文案，失败按 [failure] 上屏（null = 成功）。 */
internal fun showModTrustToast(context: Context, okMessage: String, failure: String?) {
    val message = failure ?: okMessage
    Toast.makeText(context, message, if (failure == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
}
