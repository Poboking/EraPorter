package com.eratw.port.android

/**
 * Mod 声明式设置编辑区（Wave 2F 自 SettingsActivity.kt 抽出）：设置分区、行项、编辑弹窗与校验、重置控件。
 *
 * 校验是纯函数（[validateSettingEdit]），可在桌面单测里逐条钉死；写盘归 ModSettingsStore。
 */

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.design.ShellAlertDialog
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellDialogActions
import com.eratw.port.android.ui.design.ShellField
import com.eratw.port.android.ui.design.ShellPress
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.core.mod.ModSettingsSnapshot
import com.eratw.port.core.patch.BoolSettingDeclaration
import com.eratw.port.core.patch.EnumSettingDeclaration
import com.eratw.port.core.patch.IntSettingDeclaration
import com.eratw.port.core.patch.SettingDeclaration
import com.eratw.port.platform.storage.GameStorage
import java.io.File


/**
 * per-mod 设置小节（RT2 per-mod 配置）：作者在 manifest 里声明一次，这里自动出控件。
 *
 * 值来源 = 设备侧 `mods/rt2/<packageId>.settings`（[ModSettingsStore]）；读侧对「没改过」与
 * 「值坏了 / 文件坏了」统一回退声明默认值（[ModSettingsSnapshot.resolveText]），所以坏文件
 * 只表现为「显示默认」，不会崩、不会误报。
 *
 * 控件口径：BOOL 直接拨开关（与列表启停同观感）；INT / STR / ENUM 点行开弹窗编辑 ——
 * 页面既有的编辑交互就是弹窗，不把 OutlinedTextField 塞进瀑布网格（焦点/键盘会打架）。
 * 写盘成功才刷新本地副本；失败只提示，盘上原值不变。
 *
 * ## 停用包不出编辑面（task-130 审计）
 *
 * `mod.enabled == false` 时直接早退：停用包的详情里不显示 per-mod 设置区。判据取设置页扫描
 * 出来的真源字段（[InstalledMod.enabled]，扫描处读 `ModEnablement.isDisabled`），本文件不另读
 * `.off` marker，两处口径同源、以后改启停语义不会分叉。理由两条：
 *
 * 1. 停用包的设置在本局**兑现不了**：装配期 `ModSettingsStore.snapshotsFor` 按停用标记过滤
 *    （`ModSettingsStore.kt:203` 的 `enabledOnly`），本会话中途停用后保存的那一次热通知 rebind
 *    也被同一过滤跳过（`ModRuntimeAssembly.kt:1532-1533`）。此时照常给编辑面，保存 Toast
 *    （[SettingsStrings.modSettingSaved]）与下方提示（[SettingsStrings.modSettingHint]）承诺的
 *    「下一次回合推进时生效、不用重开」就是假承诺。
 * 2. 不在引擎侧改 `notifySettingsChanged`：让刚停用的 Mod 继续吃新设置语义别扭，而且判定要跨
 *    装配期与会话期两层改，改动面远大于这里一条早退。
 *
 * 已保存值**不丢**：[ModSettingsStore.saveValues] 不检查启用状态（`ModSettingsStore.kt:159-164`），
 * 历史值留在 `mods/rt2/<packageId>.settings`；删掉停用标记重新启用后本小节照旧渲染并读到那份值。
 * 早退放在状态声明之前，重新启用时组合节点重建会重新从盘上读值，不会拿停用期的旧副本。
 */
@Composable
internal fun ModSettingsSection(
    text: SettingsStrings,
    mod: InstalledMod,
) {
    if (mod.settings.isEmpty()) return
    if (!mod.enabled) return
    val context = LocalContext.current
    // 值落点与 manifest 同目录（mods/rt2），由 gameRoot 派生：不新增调用面形参。
    val rt2Dir = remember { ModEnablement.rt2Dir(GameStorage(context).gameRoot()) }
    var values by remember(mod.packageId) { mutableStateOf(ModSettingsStore.read(rt2Dir, mod.packageId)) }
    var editing by remember(mod.packageId) { mutableStateOf<SettingDeclaration?>(null) }
    val snapshot = remember(mod.packageId, mod.settings, values) {
        ModSettingsSnapshot(mod.packageId, mod.settings, values)
    }
    val persist: (String, String) -> Unit = { key, value ->
        val ok = ModSettingsStore.saveValues(rt2Dir, mod.packageId, mapOf(key to value))
        if (ok) {
            // 重读盘上真值（而不是乐观写本地）：坏值/并发写都以盘为准。
            values = ModSettingsStore.read(rt2Dir, mod.packageId)
            // 热通知（DX-A2）：写成功才投递，投递只入队不调 mod —— 兑现唯一在 VM 线程页边界
            // （GameHost.onTurnBoundary drain → ModRuntimeSession.notifySettingsChanged）。
            // 键来自本节声明明细行循环，结构性必是声明键；终审在会话侧按会话内声明快照过滤。
            ModSettingsNotifyChannel.enqueue(mod.packageId, listOf(key))
            Toast.makeText(context, text.modSettingSaved, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, text.modSettingSaveFailed, Toast.LENGTH_LONG).show()
        }
    }
    Text(
        text = text.modSettingSectionTitle,
        color = UiColors.Text,
        style = ShellType.Caption,
        modifier = Modifier.padding(top = 8.dp),
    )
    for (decl in mod.settings) {
        ModSettingRow(
            text = text,
            decl = decl,
            value = snapshot.resolveText(decl.key),
            onEdit = { editing = decl },
            onPersist = persist,
        )
    }
    Text(
        text = text.modSettingHint,
        color = UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 4.dp),
    )
    ModSettingResetControl(text, rt2Dir, mod.packageId) { values = it }
    editing?.let { decl ->
        ModSettingEditDialog(
            text = text,
            decl = decl,
            initial = snapshot.resolveText(decl.key),
            onDismiss = { editing = null },
            onConfirm = { raw ->
                editing = null
                persist(decl.key, raw)
            },
        )
    }
}


/**
 * 单个设置项的展示行：BOOL 直接拨开关，INT / STR / ENUM 点行开编辑弹窗。
 *
 * 行内只做「显示 + 触发编辑」，值合法性与写盘全在 [ModSettingsSection]，所以坏值显示的是
 * 回退后的默认值（与 mod 侧读到的完全一致，不出现「设置页显示 X、mod 读到 Y」的分叉）。
 */
@Composable
internal fun ModSettingRow(
    text: SettingsStrings,
    decl: SettingDeclaration,
    value: String,
    onEdit: () -> Unit,
    onPersist: (String, String) -> Unit,
) {
    val label = decl.title.ifBlank { decl.key }
    if (decl is BoolSettingDeclaration) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = UiColors.Text, style = ShellType.Caption)
                ModSettingDescription(decl)
            }
            Switch(
                checked = value == "true",
                onCheckedChange = { checked -> onPersist(decl.key, if (checked) "true" else "false") },
                colors = SwitchDefaults.colors(uncheckedTrackColor = UiColors.CardAlt),
            )
        }
        return
    }
    val pressSource = remember { MutableInteractionSource() }
    Text(
        text = text.modSettingLine(label, value),
        color = UiColors.Text,
        style = ShellType.Caption,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ShellSpace.RowMinHeight)
            .background(ShellPress.tint(pressSource, UiColors.Accent))
            .clickable(
                interactionSource = pressSource,
                indication = null,
                onClick = onEdit,
            )
            .padding(vertical = 4.dp),
        maxLines = 2,
    )
    ModSettingDescription(decl)
}


/** 设置项说明正文（作者填；空则不占行）。 */
@Composable
internal fun ModSettingDescription(decl: SettingDeclaration) {
    if (decl.description.isBlank()) return
    Text(decl.description, color = UiColors.TextMuted, style = ShellType.Label)
}


/**
 * 单个设置项的编辑弹窗：INT（数字输入 + 越界 clamp 提示）/ STR（单行文本）/ ENUM（候选列表）。
 *
 * 矩形口径与页面其它弹窗一致（RoundedCornerShape(14.dp)、[EratwInk.raised]）。
 * INT 的 clamp 是「先修正显示值再让玩家确认」：弹窗里把 `raw` 改成边界值并给提示，避免
 * 「提示修正了但盘上还是旧值」这种口径分叉。正文与校验各自拆成独立函数，弹窗只做装配。
 */
@Composable
internal fun ModSettingEditDialog(
    text: SettingsStrings,
    decl: SettingDeclaration,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var raw by remember(decl.key) { mutableStateOf(initial) }
    var notice by remember(decl.key) { mutableStateOf<String?>(null) }
    ShellAlertDialog(
        title = decl.title.ifBlank { decl.key },
        onDismissRequest = onDismiss,
        actions = ShellDialogActions(
            confirmLabel = text.okText,
            onConfirm = {
                when (val outcome = validateSettingEdit(text, decl, raw)) {
                    is SettingEditOutcome.Commit -> onConfirm(outcome.value)
                    is SettingEditOutcome.Fix -> {
                        raw = outcome.raw
                        notice = outcome.notice
                    }
                }
            },
            dismissLabel = text.cancelText,
            onDismiss = onDismiss,
        ),
    ) {
        ModSettingEditBody(
            decl = decl,
            raw = raw,
            notice = notice,
            onRawChange = { typed ->
                raw = typed
                notice = null
            },
        )
    }
}


/** 编辑弹窗正文：作者说明 + 类型专属输入控件 + 校验提示（空说明不占行）。 */
@Composable
internal fun ModSettingEditBody(
    decl: SettingDeclaration,
    raw: String,
    notice: String?,
    onRawChange: (String) -> Unit,
) {
    Column {
        if (decl.description.isNotBlank()) {
            Text(decl.description, color = EratwInk.textMuted(), style = ShellType.Caption)
        }
        if (decl is EnumSettingDeclaration) {
            ModSettingEnumChoices(decl, raw, onRawChange)
        } else {
            ModSettingTextField(decl, raw, onRawChange)
        }
        notice?.let { message ->
            Text(
                text = message,
                color = EratwInk.warn(),
                style = ShellType.Label,
                modifier = Modifier.padding(top = ShellSpace.CardGap),
            )
        }
    }
}


/** ENUM 候选项：整列按钮，选中项用正文色、其余弱化。 */
@Composable
internal fun ModSettingEnumChoices(
    decl: EnumSettingDeclaration,
    raw: String,
    onRawChange: (String) -> Unit,
) {
    for (candidate in decl.candidates) {
        // 选中项用正文色、其余次级色；选中同时回填输入框，读屏侧不只有颜色一条路。
        // 两档色交给共享文本钮档承载，内部 Text 只留字阶。
        TextButton(
            onClick = { onRawChange(candidate) },
            colors = ShellButton.text(if (candidate == raw) EratwInk.text() else EratwInk.textMuted()),
        ) {
            Text(
                text = candidate,
                style = ShellType.Tab,
            )
        }
    }
}


/** INT 用数字键盘、其余用文本键盘，单行输入。 */
@Composable
internal fun ModSettingTextField(
    decl: SettingDeclaration,
    raw: String,
    onRawChange: (String) -> Unit,
) {
    val keyboardType = if (decl is IntSettingDeclaration) KeyboardType.Number else KeyboardType.Text
    OutlinedTextField(
        value = raw,
        onValueChange = onRawChange,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done),
        textStyle = ShellType.Body,
        colors = ShellField.outlined(),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}


/** 编辑结果：直接提交，或先修正显示值再等玩家确认。 */
internal sealed class SettingEditOutcome {
    data class Commit(val value: String) : SettingEditOutcome()
    data class Fix(val raw: String, val notice: String) : SettingEditOutcome()
}


/**
 * 校验一次编辑：INT 非数字报「请输入整数」、越界先修正再确认，其余类型原样提交。
 *
 * 越界修正**不**直接落盘：把修正值写回输入框、给提示，玩家再点一次确认才持久化。
 */
internal fun validateSettingEdit(
    text: SettingsStrings,
    decl: SettingDeclaration,
    raw: String,
): SettingEditOutcome {
    if (decl !is IntSettingDeclaration) return SettingEditOutcome.Commit(raw)
    val parsed = raw.trim().toLongOrNull()
    return when {
        parsed == null -> SettingEditOutcome.Fix(raw, text.modSettingInvalidInt)
        else -> {
            val clamped = parsed.coerceIn(decl.min ?: Long.MIN_VALUE, decl.max ?: Long.MAX_VALUE)
            if (clamped == parsed) {
                SettingEditOutcome.Commit(clamped.toString())
            } else {
                SettingEditOutcome.Fix(clamped.toString(), text.modSettingClamped(clamped.toString()))
            }
        }
    }
}


/**
 * 本包设置「恢复默认」控件：按钮 + 二次确认弹窗 + Toast；状态（是否在确认）全在内部 `remember`。
 *
 * ## 为什么下沉到这里而不是给 [SettingsScreen] 加形参
 * 设置页 `SettingsScreen` 已有 60+ 形参，本控件只需要 `text` / 落点目录 / 包名 / 一个「值已重读」
 * 回调，全部可从 [ModSettingsSection] 的局部状态现取；把确认态挂在页面级只会再加两条形参并让
 * 「哪一包在确认」与列表行脱节。
 *
 * ## 语义（与 [ModSettingsStore.saveValues] 同一条热生效口径）
 * 确认后**先读旧键集合，再整包删侧车**（缺文件 = 已是默认态）；删除成功才把旧键投递
 * [ModSettingsNotifyChannel]（VM 线程页边界 drain → 下一拍生效），并让调用方重读盘上值刷新
 * 本节显示。删除失败盘上原值不动，只提示失败。
 *
 * @param rt2Dir 本包设置侧车所在目录（`mods/rt2`）
 * @param packageId 目标包（控件只作用于本行所属包）
 * @param onValuesReloaded 恢复成功后回调，参数 = 重读盘上值（调用方据此重建快照）
 */
@Composable
internal fun ModSettingResetControl(
    text: SettingsStrings,
    rt2Dir: File,
    packageId: String,
    onValuesReloaded: (Map<String, String>) -> Unit,
) {
    val context = LocalContext.current
    var confirming by remember(packageId) { mutableStateOf(false) }
    Text(
        text = text.modSettingResetButton,
        color = UiColors.Warn,
        style = ShellType.Tab,
        modifier = Modifier
            .padding(top = 6.dp)
            .clickable { confirming = true },
    )
    if (!confirming) return
    ShellAlertDialog(
        title = text.modSettingResetConfirmTitle,
        onDismissRequest = { confirming = false },
        actions = ShellDialogActions(
            confirmLabel = text.modSettingResetConfirmOk,
            confirmTone = EratwInk.warn(),
            dismissLabel = text.cancelText,
            onDismiss = { confirming = false },
            onConfirm = {
                confirming = false
                val oldKeys = ModSettingsStore.read(rt2Dir, packageId).keys.toList()
                if (!ModSettingsStore.resetToDefaults(rt2Dir, packageId)) {
                    Toast.makeText(context, text.modSettingResetFailed, Toast.LENGTH_LONG).show()
                } else {
                    onValuesReloaded(ModSettingsStore.read(rt2Dir, packageId))
                    if (oldKeys.isNotEmpty()) {
                        ModSettingsNotifyChannel.enqueue(packageId, oldKeys)
                    }
                    Toast.makeText(context, text.modSettingResetDone, Toast.LENGTH_SHORT).show()
                }
            },
        ),
    ) {
        Text(text = text.modSettingResetConfirmBody, color = EratwInk.textMuted(), style = ShellType.Body)
    }
}
