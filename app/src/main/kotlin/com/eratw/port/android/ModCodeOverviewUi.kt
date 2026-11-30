package com.eratw.port.android

/**
 * 第三方代码包只读概览与 Dex 装载开关（Wave 2F 自 SettingsActivity.kt 抽出）：总闸状态、逐包版本 / 体积 / 信任态、装载器二次确认。
 *
 * 纯只读：本文件不装载、不写盘，装载结论由 ModCodeLoadReports 与调用方注入。
 */

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellAlertDialog
import com.eratw.port.android.ui.design.ShellDialogActions
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.platform.storage.GameStorage


/**
 * 总闸被拨动后的去向（纯函数，JVM 可测）：开启方向必须先过二次确认，关方向直接落盘。
 *
 * 拆成纯函数而不是把分支散在 composable 里，是为了让「开启必须确认」与「取消零写点」这两条
 * 安全性质能被桌面单测逐条钉死（[ModDexLoaderSwitchWireTest]），而不是只靠源码哨兵对字符串。
 */
internal enum class ModDexLoaderToggleAction { ASK_CONFIRM, WRITE, IGNORE }


/** [requested] 是玩家拨到的目标态，[confirmed] 是确认弹窗的结论（null = 尚未询问）。 */
internal fun modDexLoaderToggleAction(
    requested: Boolean,
    confirmed: Boolean?,
): ModDexLoaderToggleAction = when {
    confirmed == false -> ModDexLoaderToggleAction.IGNORE
    confirmed == true -> ModDexLoaderToggleAction.WRITE
    requested -> ModDexLoaderToggleAction.ASK_CONFIRM
    else -> ModDexLoaderToggleAction.WRITE
}


/**
 * dex 装载总闸开启前的二次确认（task-191）：讲清三件事 —— 同进程同权限无沙箱、出错崩溃会带走
 * 整局；只在了解来源时开启；下次进入游戏才生效。
 *
 * [visible] false 时不构造 `AlertDialog`（同 [ModTrustRevokeConfirmHost] 的 `target ?: return` 手法）。
 * 取消路径只调 [onDismiss]，**没有任何写点**：真正写盘只发生在 [onConfirm]。
 */
@Composable
internal fun ModDexLoaderConfirmHost(
    text: SettingsStrings,
    visible: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (!visible) return
    ShellAlertDialog(
        title = text.modCodeLoaderConfirmTitle,
        onDismissRequest = onDismiss,
        actions = ShellDialogActions(
            confirmLabel = text.modCodeLoaderConfirmOk,
            onConfirm = onConfirm,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = onDismiss,
        ),
    ) {
        Text(text = text.modCodeLoaderConfirmBody, color = EratwInk.text(), style = ShellType.Body)
        // 拨闸那一刻也要看见「不承诺」四条：与卡上常驻小字同一份文案（ADR-013 D5）。
        Text(
            text = text.modCodeLoaderRiskNotice,
            color = EratwInk.textMuted(),
            style = ShellType.Caption,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}


/**
 * 「第三方代码包概览」卡（ADR-013 路 B 玩家可见面 / task-162，task-191 补总闸开关）：总闸 + 每包读数。
 *
 * 数据面 = [buildModCodeOverview]（扫 `code/` 与 `*.trusted` 标记，只读），总闸读数与 rt2
 * 目录都在卡内 `remember` 取，不加 `SettingsScreen` 那 60+ 个形参。卡上唯一的动作是本卡的
 * 装载总闸开关：开启方向必须过 [ModDexLoaderConfirmHost] 二次确认（第三方机器码与应用同进程
 * 同权限、无沙箱，出错崩溃会带走整局游戏），关方向直接落盘；写盘结果按
 * [UiPrefs.setModDexLoader] 的读回校验判，失败给红字而不静默当成功。总闸关时整块只显式
 * 「未开启」——不渲染空表，免得玩家把「未开启」误读成「本机没装」。
 *
 * [trustRevision] 由宿主在信任卡确认 / 撤销落盘后递增（task-165）；[gateRevision] 是本卡
 * 自己在总闸落盘成功后递增的局部 revision（task-191）—— 两者都只是重扫的 `remember` key，
 * 让同页读数即时翻转，卡片仍然不新增 `SettingsScreen` 形参。
 */
@Composable
internal fun ModCodeOverviewCard(text: SettingsStrings, trustRevision: Int) {
    val context = LocalContext.current
    var gateRevision by remember { mutableIntStateOf(0) }
    var confirmEnable by remember { mutableStateOf(false) }
    var writeFailed by remember { mutableStateOf(false) }
    val overview = remember(context, trustRevision, gateRevision) {
        val enabled = UiPrefs.modDexLoaderEnabled(context)
        val rt2Dir = runCatching { ModEnablement.rt2Dir(GameStorage(context).gameRoot()) }.getOrNull()
        // task-195：装配期发布的最近一次装载结论（进程内快照，不落盘）；拿不到就照「—」口径。
        buildModCodeOverview(rt2Dir, enabled, loadReport = ModCodeLoadReports.last)
    }
    fun writeGate(enabled: Boolean) {
        if (UiPrefs.setModDexLoader(context, enabled)) {
            writeFailed = false
            gateRevision += 1
        } else {
            writeFailed = true
        }
    }
    SettingsCard {
        SectionTitle(text.modCodeOverviewTitle)
        Text(text.modCodeOverviewHint, color = UiColors.TextMuted, style = ShellType.Label)
        Text(
            text = modCodeGateLine(text, overview.dexLoaderEnabled),
            color = if (overview.dexLoaderEnabled) UiColors.Text else UiColors.Warn,
            style = ShellType.Caption,
            modifier = Modifier.padding(top = 4.dp),
        )
        SwitchRow(
            title = text.modCodeLoaderSwitchTitle,
            hint = text.modCodeLoaderSwitchHint,
            checked = overview.dexLoaderEnabled,
            onCheckedChange = { requested ->
                when (modDexLoaderToggleAction(requested, confirmed = null)) {
                    ModDexLoaderToggleAction.ASK_CONFIRM -> {
                        writeFailed = false
                        confirmEnable = true
                    }
                    ModDexLoaderToggleAction.WRITE -> writeGate(requested)
                    ModDexLoaderToggleAction.IGNORE -> Unit
                }
            },
        )
        if (writeFailed) {
            Text(text.modCodeLoaderWriteFailed, color = UiColors.Warn, style = ShellType.Caption)
        }
        // ADR-013 D5「不承诺」边界（task-191 同批补全）：常驻小字，两个闸态都看得见——没拨闸的
        // 玩家也该知道自己放弃了什么。确认弹窗渲染同一份文案，语义只此一处。
        Text(
            text = text.modCodeLoaderRiskNotice,
            color = UiColors.TextMuted,
            style = ShellType.Caption,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (overview.gateOff) return@SettingsCard
        ModCodeOverviewRows(text = text, overview = overview)
    }
    ModDexLoaderConfirmHost(
        text = text,
        visible = confirmEnable,
        onDismiss = { confirmEnable = false },
        onConfirm = {
            confirmEnable = false
            writeGate(true)
        },
    )
}


/**
 * 总闸开启后的逐包读数块：坏档给一行红字、空表给一行诚实的「没有包」，否则逐行 [ModCodeRowView]。
 *
 * 从 [ModCodeOverviewCard] 抽出，只为守住 detekt 的 `LongMethod` 阈值（60 行）；语义照搬，不含写点。
 */
@Composable
internal fun ModCodeOverviewRows(text: SettingsStrings, overview: ModCodeOverview) {
    if (overview.readFailed) {
        Text(text.modCodeOverviewUnreadable, color = UiColors.Warn, style = ShellType.Label)
        return
    }
    if (overview.empty) {
        Text(text.modCodeOverviewEmpty, color = UiColors.TextMuted, style = ShellType.Caption)
    }
    for (row in overview.rows) {
        ModCodeRowView(text = text, row = row)
    }
}


/** 单个代码包读数：包名 · 版本数 · 体积，第二行信任态（绿 = 已信任 / 黄 = 未信任或身份坏档），第三行装载结论。 */
@Composable
internal fun ModCodeRowView(text: SettingsStrings, row: ModCodeRow) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(modCodeRowReadout(text, row), color = UiColors.Text, style = ShellType.Tab)
        Text(
            text = modCodeRowTrustLabel(text, row),
            color = if (row.trusted) UiColors.Accent else UiColors.Warn,
            style = ShellType.Label,
        )
        // task-195：本次启动的装载结论（缺数据显式「—」）；问题态用 Warn 色，与 Mod 管理行同形。
        ModCodeDetailLine(
            text = modCodeLoadLine(text, row),
            warn = row.loadConclusion != null && row.loadConclusion.outcome != CodeCarrierOutcome.LOADED,
        )
        // Lane DZ（ERAFIN2）：结论非「已生效」的行给「重试装载」入口——请求进既有
        // [ModReinstallRequests] 队列，VM 线程页边界由 GameHost 消费：内置载体定取口
        // 不在册（第三方 dex 包不在 ModCarrierRegistry）时回退 dex 供给核单包取件
        // 现造新实例；玩家侧状态变化（停用 / 总闸关 / 盘面清理）= 消费端静默作废，
        // 与队列既有语义同源。按钮与等待提示复用 Lane DZ 既有三语键，零新增文案。
        if (row.loadConclusion != null && row.loadConclusion.outcome != CodeCarrierOutcome.LOADED) {
            ModReinstallRetryButton(text = text, onClick = {
                ModReinstallRequests.request(row.packageId)
                Toast.makeText(context, text.modManageRetryQueued, Toast.LENGTH_SHORT).show()
            })
        }
    }
}


/**
 * 「代码」读数行小字：Mod 管理行与代码包概览行共用同一渲染（问题态 Warn、已生效 / 缺数据次要色）。
 *
 * 抽出来是为了让 task-195 的装载结论行与 task-179 的代码态行**同一副长相**，同时不给
 * [SettingsScreen] / [ModManageCard] 加形参。
 */
@Composable
internal fun ModCodeDetailLine(text: String, warn: Boolean) {
    Text(
        text = text,
        color = if (warn) UiColors.Warn else UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 2.dp),
    )
}


/** 详情里的模块配对读数：缺 `.erbm` = 半成品（导入包），有 = 已配对，没有也不该有 = 内置载体。 */
internal fun modModuleStatus(text: SettingsStrings, mod: InstalledMod): String = when {
    mod.missingModule -> text.modManageModuleMissing
    mod.hasModule -> text.modManageModulePaired
    else -> text.modManageModuleBuiltin
}


/** 来源标签（列表小字与详情共用，避免两处映射漂移）。 */
internal fun modSourceLabel(text: SettingsStrings, source: ModSource): String = when (source) {
    ModSource.BUILTIN -> text.modManageSourceBuiltin
    ModSource.DATA_PACKAGE -> text.modManageSourceData
    ModSource.IMPORTED -> text.modManageSourceImported
}
