package com.eratw.port.android

import com.eratw.port.android.market.MarketBridgeOutcome

/**
 * 一次失败记账的元数据（阶段 / 耗时 / 版本 / 时刻）——四个字段必须一起传，收成一个对象
 * 既让调用点少一层散装实参，也把「后台线程取好快照」这件事表达出来。
 */
internal data class FailureMeta(
    /** 失败停在哪一相位（[ModImportStage.name]；市场桥 = `MARKET_BRIDGE`）。 */
    val stage: String,
    /** 起跑至失败的耗时（毫秒）。 */
    val elapsedMs: Long,
    /** 应用 versionName（构建注入值）。 */
    val version: String,
    /** 记账时刻（毫秒时间戳）。 */
    val atMs: Long,
)

/**
 * B5 失败台账的「事件 → 记录」映射（纯 JVM，无 Android / 无 IO）。
 *
 * 把导入线程收口处的 [ModImportEvent] 与市场桥 [MarketBridgeOutcome] 折成一组
 * [ModFailureEntry]，交给 [ModFailureLedger.record] 落盘。之所以抽成纯函数：映射规则
 * （单包一条、批量按项一条且共享 batchId、成功空表）必须可 JVM 单测钉死，不塞进 7000 行的
 * SettingsActivity。
 */
internal object ModFailureRecording {

    /** 单包/批导入事件 → 失败记录（成功 = 空表）。 */
    fun entriesForImportEvent(
        event: ModImportEvent,
        meta: FailureMeta,
        singlePackageName: String = "选中文件",
    ): List<ModFailureEntry> = when (event) {
        is ModImportEvent.ImportFailed ->
            listOf(entry(event.kind.name, singlePackageName, null, meta, event.message))
        is ModImportEvent.BatchImportFinished -> batchEntries(event.outcome, meta)
        else -> emptyList()
    }

    /** 批结果：逐失败项各一条（共享 batchId）+ 批级失败一条。 */
    private fun batchEntries(outcome: ModImportBatchOutcome, meta: FailureMeta): List<ModFailureEntry> {
        val batchId = "batch-${meta.atMs}"
        val failed = outcome.items.mapNotNull { item ->
            val failure = item.outcome as? ModImportOutcome.Failed ?: return@mapNotNull null
            entry(failure.kind.name, item.zipName, batchId, meta, failure.message)
        }
        val batchFailure = outcome.batchFailure?.let { failure ->
            entry(failure.kind.name, "选中文件", batchId, meta, failure.message)
        }
        return failed + listOfNotNull(batchFailure)
    }

    /** 市场桥结果 → 失败记录（成功 = null）；kind/stage 固定 MARKET_BRIDGE。 */
    fun entryForMarketBridge(
        name: String,
        outcome: MarketBridgeOutcome,
        meta: FailureMeta,
    ): ModFailureEntry? {
        val message = when (outcome) {
            is MarketBridgeOutcome.Ok -> return null
            MarketBridgeOutcome.NotFound -> "已装目录不存在"
            MarketBridgeOutcome.EmptyPack -> "包内没有可导入的源文件"
            is MarketBridgeOutcome.ImportFailed -> outcome.failure.message
            is MarketBridgeOutcome.LedgerFailed -> outcome.problem
        }
        val bridgeMeta = meta.copy(stage = MARKET_BRIDGE)
        return entry(MARKET_BRIDGE, name, null, bridgeMeta, message)
    }

    private fun entry(
        kind: String,
        packageName: String,
        batchId: String?,
        meta: FailureMeta,
        message: String,
    ) = ModFailureEntry(
        kind = kind,
        stage = meta.stage,
        packageName = packageName,
        batchId = batchId,
        elapsedMs = meta.elapsedMs,
        atMs = meta.atMs,
        version = meta.version,
        message = message,
    )

    /** 市场桥失败的 kind / stage 固定值（玩家面标题由 [modImportFailureTitle] 的未知值分支兜）。 */
    const val MARKET_BRIDGE = "MARKET_BRIDGE"
}
