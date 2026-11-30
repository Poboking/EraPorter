package com.eratw.port.android

import com.eratw.port.android.market.MarketBridgeOutcome
import java.io.IOException

/**
 * B5 失败台账的壳层接线（薄封装，纯 JVM 可测）：把 [ModFailureRecording] 的映射结果与
 * [ModFailureLedger] 的落盘连起来，并把写/读失败**吞成旁路诊断**（不覆盖玩家失败面）。
 *
 * 吞掉的异常经 [onDiagnostic] 上报（生产 = Log.w；测试 = 收集断言）。这样「台账写不进去时
 * 玩家失败面原样上屏」是可 JVM 单测的——record 永不抛，失败只进诊断回调。
 *
 * 只捕获 [IOException]：[ModFailureLedger] 的读写失败面就是 IO（目录建不出 / 追加失败 /
 * compact 失败 / 读不出来），非 IO 的编程错误应当冒出去暴露，不在这里被静默吃掉。
 *
 * @param ledger 台账本体（生产 = `<filesDir>/modimport/failures.jsonl`；测试临时文件）。
 * @param version 应用 versionName（调用方取好快照）。
 * @param onDiagnostic 旁路诊断出口（写/读失败的原因）。
 */
internal class ModFailureRecorder(
    private val ledger: ModFailureLedger,
    private val version: String,
    private val onDiagnostic: (String, Throwable) -> Unit = { _, _ -> },
) {
    /** SAF 导入事件收口：映射失败项为记录并落盘（写失败只诊断，不抛）。 */
    fun recordSaf(
        event: ModImportEvent,
        meta: FailureMeta,
        singlePackageName: String,
    ) {
        val entries = ModFailureRecording.entriesForImportEvent(event, meta, singlePackageName)
        writeAll(entries)
    }

    /** 市场桥结果收口：失败态落一条（成功 = 空表，写失败只诊断）。 */
    fun recordMarket(name: String, outcome: MarketBridgeOutcome, meta: FailureMeta) {
        writeAll(listOfNotNull(ModFailureRecording.entryForMarketBridge(name, outcome, meta)))
    }

    /** 最近失败（回看入口）：读失败 = 空表 + 诊断，不抛。 */
    fun recent(limit: Int): List<ModFailureEntry> = try {
        ledger.recent(limit)
    } catch (e: IOException) {
        onDiagnostic("失败台账读不出来", e)
        emptyList()
    }

    private fun writeAll(entries: List<ModFailureEntry>) {
        for (entry in entries) {
            try {
                ledger.record(entry)
            } catch (e: IOException) {
                // 旁路：记账失败绝不盖掉玩家的失败面，只留诊断。
                onDiagnostic("失败台账写入被跳过", e)
            }
        }
    }

    /** 当前版本读数（调用方拼 [FailureMeta] 时用，免得各调用点自己取一遍 BuildConfig）。 */
    fun metaOf(stage: String, elapsedMs: Long, atMs: Long): FailureMeta =
        FailureMeta(stage = stage, elapsedMs = elapsedMs, version = version, atMs = atMs)
}
