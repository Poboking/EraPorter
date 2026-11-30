package com.eratw.port.android.market

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.eratw.port.android.ui.EratwGhostButton
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.EratwText
import com.eratw.port.android.ui.EratwTextTone

/**
 * 更新抬头（C3）：三态计数一行 + 「全部更新」按钮 + 上一轮汇报（成功/失败数与可定位的失败项）。
 *
 * 计数读 `state.groups` 各行的 update 表（服务算好的那份，本层不重算版本）；没装过的行 update 为
 * null，不进计数 —— 于是「市场里一条都没装过」时这整块不出现。失败项按名称 + 版本 + 原因逐行列出，
 * 玩家能指着名字回查那一行；这不是「报警汇总」，是定位面。
 *
 * 单独一个文件：`MarketUi.kt` 的私有函数数已到 detekt 的档（加一枚就顶破），而这块是能独立
 * 讲清楚的子面（三态读数 + 批量回执），拆出来比给阈值开口子干净。
 */
@Composable
internal fun MarketUpdateBar(
    state: MarketViewModel.MarketUiState,
    copy: MarketCopy,
    actions: MarketChromeActions,
) {
    val tally = MarketUpdateBatch.tally(
        state.groups.flatMap { it.rows }.associate { MarketViewModel.indexRowKey(it.entry) to it.update },
    )
    if (tally.checked == 0) return
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EratwText(
                text = copy.fill(copy.updateTallyFormat, tally.updatable, tally.latest, tally.failed),
                tone = EratwTextTone.NOTE,
                modifier = Modifier.weight(1f),
            )
            actions.onUpdateAll?.let { run ->
                EratwGhostButton(
                    text = copy.fill(copy.updateAllButtonFormat, tally.updatable),
                    onClick = run,
                    // 没有可更新项 / 别的 mutation 占着闸 / 正在拉取 ⇒ 不亮（不演死按钮）。
                    enabled = tally.hasUpdatable && state.installingKey == null && !state.busy,
                )
            }
        }
        if (tally.ahead > 0) {
            EratwText(text = copy.fill(copy.updateAheadTallyFormat, tally.ahead), tone = EratwTextTone.NOTE)
        }
        state.updateReport?.let { report ->
            EratwText(
                text = copy.fill(copy.updateBatchDoneFormat, report.done, report.failures.size, report.attempted),
                tone = EratwTextTone.NOTE,
            )
            for (failure in report.failures) {
                EratwText(
                    text = copy.fill(
                        copy.updateBatchFailedLineFormat,
                        failure.name,
                        failure.version,
                        failure.reason,
                    ),
                    tone = EratwTextTone.NOTE,
                    colorOverride = EratwInk.amber(),
                )
            }
        }
    }
}
