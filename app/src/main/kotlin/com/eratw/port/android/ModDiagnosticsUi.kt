package com.eratw.port.android

/**
 * Mod 只读诊断与导出（Wave 2F 自 SettingsActivity.kt 抽出）：运行读数卡、复制诊断、快照导出入口。
 *
 * 拼装是纯函数（[buildModDiagnosticReport]），取数集中在 [collectModDiagnosticSnapshot]；本文件只留卡片与弹窗壳。
 */

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellShape
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellType


/**
 * Mod 运行时诊断卡（RT2-GATE-OPEN，2026-11-17）：**release 玩家面**的只读摘要 + 复制。
 *
 * 与 `DevToolsHost.modgate`（仅 debug 包）共用同一读数源 [ModGateDiagnostics]；四项读数
 * = 总闸 / 本局 Mod 运行时 / Mod 计数 / 存档侧车。摘要**没有任何写入面**：不写偏好、不改
 * 装配状态、不删文件，取不到就按空/未装配降级。
 *
 * 独立成卡（而不塞进 [ModManageCard]）的理由：诊断读数不属于「已安装的 Mod」这一件事；
 * 混在一起会同时撑爆那张卡的形参表（detekt LongParameterList）与行长（LongMethod）。
 * 文案全取 `SettingsStrings` 三语表，不内联玩家可见字面量。
 */
@Composable
internal fun ModDiagnosticsCard(
    text: SettingsStrings,
    diagnostics: ModGateDiagnostics.Snapshot,
    onCopy: () -> Unit,
) {
    SettingsCard {
        SectionTitle(text.modDiagnosticsTitle)
        Text(
            text = text.modDiagnosticsHint,
            color = UiColors.TextMuted,
            style = ShellType.Label,
        )
        for (line in modDiagnosticsLines(text, diagnostics)) {
            Text(
                text = line,
                color = UiColors.Text,
                style = ShellType.Caption,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        OutlinedButton(
            onClick = onCopy,
            shape = ShellShape.Chip,
            colors = ShellButton.outlined(),
            border = ShellButton.border(),
            modifier = Modifier
                .padding(top = 8.dp)
                .heightIn(min = ShellSpace.TouchMin),
        ) {
            Text(text.modDiagnosticsCopy, color = UiColors.Text, style = ShellType.Body)
        }
    }
}


/**
 * 诊断摘要四行（屏显与复制共用一份拼装：两处不许各写一套口径）。
 *
 * 语言只取调用方传入的 [text]（壳层单路），不在这里判 Locale。
 */
internal fun modDiagnosticsLines(
    text: SettingsStrings,
    diagnostics: ModGateDiagnostics.Snapshot,
): List<String> = listOf(
    if (diagnostics.gate) text.modDiagnosticsGateOn else text.modDiagnosticsGateOff,
    if (diagnostics.sessionAttached) {
        text.modDiagnosticsSessionOn
    } else {
        text.modDiagnosticsSessionOff
    },
    text.modDiagnosticsMods(diagnostics.installed, diagnostics.enabled, diagnostics.unreadable),
    text.modDiagnosticsSidecars(diagnostics.sidecars, diagnostics.sidecarBytes),
)


/**
 * 「复制诊断信息」：把 [modDiagnosticsLines] 的同一份拼装写进剪贴板并提示。
 *
 * 独立成函数让 `SettingsScreen` 的 item 块只留一行声明式调用（复制的副作用不散在 UI 树里）；
 * 文案仍只取传入的 [text]（壳层单路），[context] 只用于取系统剪贴板与 Toast。
 */
internal fun copyModDiagnostics(
    context: Context,
    text: SettingsStrings,
    diagnostics: ModGateDiagnostics.Snapshot,
) {
    val payload = modDiagnosticsLines(text, diagnostics).joinToString("\n")
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("eratw-mod-diagnostics", payload))
    Toast.makeText(context, text.modDiagnosticsCopied, Toast.LENGTH_SHORT).show()
}


/**
 * 把任意文本写进剪贴板并 Toast 确认（KI-4 报错页/成功页的复制口；照 [copyModDiagnostics]
 * 同口径，标签独立便于玩家回找）。[toastText] 由调用点从当前语言档取好传入
 * （[ModImportCopy.copyDoneToast]），本函数不判语言。
 */
internal fun copyTextToClipboard(activity: SettingsActivity, payload: String, toastText: String) {
    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("eratw-kojo-report", payload))
    Toast.makeText(activity, toastText, Toast.LENGTH_SHORT).show()
}


/**
 * 「导出诊断」（task-172）：点一次把 [buildModDiagnosticReport] 拼好的只读快照弹成等宽可滚文本，
 * 弹窗里可整段复制。
 *
 * 体检面拆分：拼装是纯 JVM 函数（单测覆盖），取数集中到 [collectModDiagnosticSnapshot]，
 * 本 composable 只留 remember + 弹窗壳——照 ModTrustCard / ModCodeOverviewCard 的自装配范式，
 * 不给 `SettingsScreen` 那 60+ 个形参加参，也不改 [ModManageCard] 的 5 参签名。
 */
@Composable
internal fun ModDiagnosticExportCard(
    text: SettingsStrings,
    scan: ModManageScan,
    failures: Map<String, String>,
) {
    val context = LocalContext.current
    var report by remember { mutableStateOf<String?>(null) }
    SettingsCard {
        Text(text.modDiagnosticExportHint, color = UiColors.TextMuted, style = ShellType.Label)
        TextButton(
            onClick = {
                val input = collectModDiagnosticSnapshot(context, scan, failures)
                report = buildModDiagnosticReport(input)
            },
            colors = ShellButton.text(UiColors.Accent),
        ) {
            Text(text.modDiagnosticExport, style = ShellType.Tab)
        }
    }
    val snapshot = report
    if (snapshot != null) {
        ModDiagnosticReportDialog(text = text, report = snapshot, onDismiss = { report = null })
    }
}
