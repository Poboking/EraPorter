package com.eratw.port.android

/**
 * Mod 管理详情面（Wave 2F 自 SettingsActivity.kt 抽出）：详情折叠区、运行日志查看、卸载确认、重编与失败读数。
 *
 * 卸载的落盘语义在 [uninstallModAndQueueReclaim] 与 ModManageUninstall；本文件只负责把结果读成行。
 */

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellAlertDialog
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellDialogActions
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.platform.storage.GameStorage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/**
 * 展开后的详情：包名 / 版本 / 作者 / 来源 / 说明全文 / `.erbm` 配对状态 / 卸载入口。
 *
 * 内置载体（[ModSource.BUILTIN]）随游戏本体提供、删了没法从游戏内恢复，所以只给说明不给卸载按钮；
 * 导入包与数据包给「卸载」（卡里走二次确认）。
 */
@Composable
internal fun ModManageDetails(
    text: SettingsStrings,
    mod: InstalledMod,
    actions: ModManageActions,
) {
    var confirmingUninstall by remember(mod.packageId) { mutableStateOf(false) }
    ModManageDetailLine(text, text.modManageDetailPackageId, mod.packageId)
    if (mod.version.isNotBlank()) {
        ModManageDetailLine(text, text.modManageDetailVersion, mod.version)
    }
    if (mod.author.isNotBlank()) {
        ModManageDetailLine(text, text.modManageDetailAuthor, mod.author)
    }
    ModManageDetailLine(text, text.modManageDetailSource, modSourceLabel(text, mod.source))
    Text(
        text = text.modManageDetailDescription,
        color = UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = mod.description.ifBlank { text.modManageDescriptionEmpty },
        color = UiColors.Text,
        style = ShellType.Caption,
    )
    Text(
        text = modModuleStatus(text, mod),
        color = if (mod.missingModule) UiColors.Warn else UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 4.dp),
    )
    ModSettingsSection(text, mod)
    // 每包日志回看入口（MODDX4-G8）：本会话该包最近发出的日志（诊断面，与上方失败行同族）。
    ModLogViewerSection(mod)
    // 重编入口只给「导入包」（`kojo-*`）：内置/数据包没有 `.sources` 留档源，无可重编。
    if (mod.source == ModSource.IMPORTED) {
        ModRecompileSection(text, mod, actions.recompileCopy)
    }
    if (mod.source == ModSource.BUILTIN) {
        Text(
            text = text.modManageUninstallBuiltin,
            color = UiColors.TextMuted,
            style = ShellType.Label,
            modifier = Modifier.padding(top = 6.dp),
        )
    } else {
        TextButton(onClick = { confirmingUninstall = true }, colors = ShellButton.text(UiColors.Warn)) {
            Text(text.modManageUninstall, style = ShellType.Tab)
        }
    }
    if (confirmingUninstall) {
        // 预览只在确认框打开时现取（Lane uninstallpreview）：读盘只读、不写盘、不删文件。
        val impactLines = remember(mod.packageId) { actions.uninstallImpact(mod) }
        ModUninstallDialog(
            text = text,
            modTitle = mod.title,
            impactLines = impactLines,
            onConfirm = {
                confirmingUninstall = false
                actions.onUninstall(mod)
            },
            onDismiss = { confirmingUninstall = false },
        )
    }
}


/**
 * 每包日志回看小节（MODDX4-G8）：入口按钮展开本会话该包最近发出的日志（core 侧每包有界环
 * 的只读快照，经 [ModRuntimeLogViewerEntry] 现取宿主聚合缝 `ModRuntimeHost.recentLogs`）。
 *
 * 快照语义：每次展开/再展开那一拍现读——环在页面停留期间继续写入不改变已取得的快照
 * （G2 环 KDoc 的只读副本口径），玩家想看最新就再点一次入口。无会话 / 未接线 / 无日志
 * ⇒ 诚实空态文案（fail-closed，不造假数据）；空态对玩家是同一件事：当前没有可回看的日志。
 *
 * 文案取 [ModUiCopy]（mod 域三语表，AGENTS §6；`SettingsStrings` 属另一 lane 禁改），
 * 语言单路 `UiPrefs.settingsLanguage(context)`（照 MainActivity 浮层 `ModUiCopy.of(...)` 的
 * 既有取法，只在 UI 线程读）；日志正文是取证面，不进文案表（AGENTS §6 口径）。
 * 本节不进 `SettingsScreen` 的 60+ 形参签名、不改 [ModManageCard] 的 5 参签名——
 * 自装配读 [ModRuntimeLogViewerEntry]，与 ModTrustCard / ModCodeOverviewCard 同范式。
 */
@Composable
internal fun ModLogViewerSection(mod: InstalledMod) {
    val context = LocalContext.current
    val copy = ModUiCopy.of(UiPrefs.settingsLanguage(context))
    var expanded by remember(mod.packageId) { mutableStateOf(false) }
    var revision by remember(mod.packageId) { mutableIntStateOf(0) }
    TextButton(
        onClick = {
            expanded = !expanded
            revision++
        },
        colors = ShellButton.text(UiColors.Accent),
    ) {
        Text(copy.logViewerLabel, style = ShellType.Tab)
    }
    if (!expanded) return
    val lines = remember(mod.packageId, revision) { ModRuntimeLogViewerEntry.read(mod.packageId) }
    if (lines.isEmpty()) {
        Text(copy.logViewerEmpty, color = UiColors.TextMuted, style = ShellType.Label)
    } else {
        Text(
            text = lines.joinToString("\n"),
            color = UiColors.Text,
            style = ShellType.Overline,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 240.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 2.dp),
        )
        TextButton(onClick = { copyModLogs(context, copy, lines) }, colors = ShellButton.text(UiColors.Accent)) {
            Text(copy.logViewerCopy, style = ShellType.Tab)
        }
    }
}


/** 把最近日志快照整段写进剪贴板并提示（照 [copyModDiagnostics] 同口径，标签独立便于玩家回找）。 */
internal fun copyModLogs(context: Context, copy: ModUiCopy, lines: List<String>) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("eratw-mod-recent-logs", lines.joinToString("\n")))
    Toast.makeText(context, copy.logViewerCopied, Toast.LENGTH_SHORT).show()
}


/**
 * 卸载二次确认对话框（防玩家误删导入包）：确认才真删盘上三件套 + 停用标记。
 *
 * 状态由调用方持有（每条详情一个 `confirmingUninstall`），本函数只画对话框。
 * [impactLines] 是卸载会删掉的各类读数（只读预览，首行小标题由文案表出），插在正文下面。
 */
@Composable
internal fun ModUninstallDialog(
    text: SettingsStrings,
    modTitle: String,
    impactLines: List<String>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ShellAlertDialog(
        title = text.modManageUninstallConfirmTitle,
        onDismissRequest = onDismiss,
        actions = ShellDialogActions(
            confirmLabel = text.modManageUninstall,
            onConfirm = onConfirm,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = onDismiss,
        ),
    ) {
        Text(
            text = text.modManageUninstallConfirmBody(modTitle),
            color = EratwInk.text(),
            style = ShellType.Body,
        )
        impactLines.forEach { line ->
            Text(
                text = line,
                color = EratwInk.textMuted(),
                style = ShellType.Caption,
            )
        }
    }
}


/**
 * 导入包的重编入口：「重新编译」按钮 + 三态提示（成功 / 无变化 / 失败）。
 *
 * 状态全在本段（`remember(mod.packageId)`），不进 `SettingsScreen` 的 60+ 形参；编译在
 * `Dispatchers.IO` 上跑（[ModRecompiler.recompile] 全程编译器 + 盘面 IO），结果回主线程
 * 落提示。[copy] 是壳层在起协程前取好的语言口径（纯层不碰 SharedPreferences，照
 * `UpdateCopy` 的既有约束）。重编只换盘上 `.erbm` / `.manifest`，不改变列表读数
 * （启用态 / 模块在场），所以成功后不重扫 [ModManageScan]。
 */
@Composable
internal fun ModRecompileSection(text: SettingsStrings, mod: InstalledMod, copy: ModImportCopy) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gameRoot = remember { GameStorage(context).gameRoot() }
    var busy by remember(mod.packageId) { mutableStateOf(false) }
    var notice by remember(mod.packageId) { mutableStateOf<String?>(null) }
    TextButton(
        enabled = !busy,
        colors = ShellButton.text(),
        onClick = {
            busy = true
            notice = null
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    ModRecompiler.recompile(gameRoot, mod.packageId, copy)
                }
                busy = false
                notice = when (result) {
                    is RecompileResult.Updated -> text.modManageRecompileDone(mod.title)
                    is RecompileResult.Skipped ->
                        if (result.reason == ModRecompiler.SKIP_REASON_UP_TO_DATE) {
                            text.modManageRecompileUpToDate
                        } else {
                            text.modManageRecompileFailed(mod.title, result.reason)
                        }
                    is RecompileResult.Failed -> text.modManageRecompileFailed(mod.title, result.message)
                }
            }
        },
    ) {
        Text(
            text = if (busy) text.modManageRecompileBusy else text.modManageRecompile,
            style = ShellType.Tab,
        )
    }
    notice?.let {
        Text(text = it, color = UiColors.TextMuted, style = ShellType.Label)
    }
    Text(
        text = text.modManageRecompileHint,
        color = UiColors.TextMuted,
        style = ShellType.Label,
    )
}


/** 详情单行：标签 + 值（统一字号/颜色，避免组合代码里出现超长行）。 */
@Composable
internal fun ModManageDetailLine(text: SettingsStrings, label: String, value: String) {
    Text(
        text = text.modManageDetailLine(label, value),
        color = UiColors.Text,
        style = ShellType.Caption,
    )
}


/** 装载失败小节：标题 + 逐条「标题：异常摘要」（空表不占位）。 */
@Composable
internal fun ModManageFailures(
    text: SettingsStrings,
    failures: Map<String, String>,
    installed: List<InstalledMod>,
) {
    if (failures.isEmpty()) return
    val titles = installed.associate { it.packageId to it.title }
    Text(
        text = text.modManageFailureHeading,
        color = UiColors.Warn,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 8.dp),
    )
    for ((packageId, reason) in failures) {
        Text(
            text = text.modManageFailureLine(titles[packageId] ?: packageId, reason),
            color = UiColors.TextMuted,
            style = ShellType.Label,
        )
    }
}


/** 坏 manifest 小字：前缀 + 文件名/原因列表（扫描结果，不是装载结论）。 */
@Composable
internal fun ModManageBrokenLine(text: SettingsStrings, skipped: List<String>) {
    if (skipped.isEmpty()) return
    Text(
        text = text.modManageBrokenPrefix + skipped.joinToString("、"),
        color = UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 6.dp),
    )
}


/**
 * 卸载入口的唯一实现（设置页闭包与 e2e 共用）：先解析运行期身份，再卸载，成功才投递回收。
 *
 * 身份必须在删成员**之前**解析：`.codeid` 侧车本身是包的成员，卸载会删掉它，事后再解析就只能读到
 * 「侧车缺失」而退回磁盘身份（= 又一次写错键）。身份不可判时 [queueStorageReclaimAfterUninstall]
 * 只留日志、不投递。
 *
 * @return true = 盘上成员删净（与 [ModManageUninstall.uninstall] 同口径）
 */
internal fun uninstallModAndQueueReclaim(rt2Dir: File, diskPackageId: String): Boolean {
    val runtimeId = ModTrustStore.resolveRuntimeId(rt2Dir, diskPackageId)
    val removed = runCatching {
        ModManageUninstall.uninstall(rt2Dir, diskPackageId)
    }.getOrDefault(false)
    if (removed) {
        queueStorageReclaimAfterUninstall(runtimeId, diskPackageId)
    }
    return removed
}


/**
 * 卸载成功后的 storage 段回收投递：键 = 运行期身份（与 `storage.activate` 同源，task-199）。
 *
 * [runtimeId] 由调用方在删盘上成员**之前**解析（`.codeid` 侧车本身会被卸载删掉）；null = 身份不可判
 * （侧车损坏 / 包名非法），此时宁可不投递也不猜一个 id —— 段留在内存容器里，抓取侧按持久台账让它
 * 在下次存档减掉，只是本局内存不即时摘除。
 */
internal fun queueStorageReclaimAfterUninstall(runtimeId: String?, diskPackageId: String) {
    if (runtimeId == null) {
        // 纯 JVM 单测没有 mock android.util.Log；日志失败不得影响卸载主流程（同 ModManageUninstall 口径）。
        runCatching {
            Log.w(
                SETTINGS_LOG_TAG,
                "卸载后 storage 回收未投递：运行期身份不可判（侧车损坏或包名非法）pkg=$diskPackageId",
            )
        }
        return
    }
    ModStorageReclaimRequests.request(runtimeId)
}
