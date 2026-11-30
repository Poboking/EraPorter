package com.eratw.port.android

import com.eratw.port.android.market.MarketBridgeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B5 收尾的「事件 → 台账记录」映射（纯 JVM）：
 * 单包失败一条、批量按项每条带 batchId、成功空表、市场桥失败各态上账。
 */
class ModFailureRecordingTest {

    private val report = ModPatchReportSnapshot(
        loadedPatches = emptyList(),
        failures = emptyList(),
        warnings = emptyList(),
        rolledBack = false,
        storedPatchFiles = emptyList(),
    )

    private fun meta(stage: String = "COMPILE", atMs: Long = 999L) =
        FailureMeta(stage = stage, elapsedMs = 1234L, version = "0.2.486", atMs = atMs)

    @Test
    fun `单包失败一条且字段齐`() {
        val event = ModImportEvent.ImportFailed(ModImportFailureKind.COMPILE, "编译原话", report)
        val entries = ModFailureRecording.entriesForImportEvent(event, meta(), "口上.zip")
        assertEquals(1, entries.size)
        assertEquals("COMPILE", entries[0].kind)
        assertEquals("COMPILE", entries[0].stage)
        assertEquals("口上.zip", entries[0].packageName)
        assertNull(entries[0].batchId)
        assertEquals(1234L, entries[0].elapsedMs)
        assertEquals(999L, entries[0].atMs)
        assertEquals("0.2.486", entries[0].version)
        assertEquals("编译原话", entries[0].message)
    }

    @Test
    fun `批量按项——每个失败项一条且共享batchId成功项不上账`() {
        val fail2 = ModImportOutcome.Failed(ModImportFailureKind.IDENTITY, "身份不符")
        val fail3 = ModImportOutcome.Failed(ModImportFailureKind.STORAGE, "盘满")
        val batch = ModImportBatchOutcome(
            items = listOf(
                ModImportBatchOutcome.Item("第1个.zip", ModImportOutcome.Imported(importedDetail())),
                ModImportBatchOutcome.Item("第2个.zip", fail2),
                ModImportBatchOutcome.Item("第3个.zip", fail3),
            ),
        )
        val entries = ModFailureRecording.entriesForImportEvent(
            ModImportEvent.BatchImportFinished(batch, report), meta("WRITE", 111L),
        )
        assertEquals(2, entries.size)
        assertEquals(listOf("第2个.zip", "第3个.zip"), entries.map { it.packageName })
        assertEquals(setOf("batch-111"), entries.map { it.batchId }.toSet())
        assertEquals(listOf("身份不符", "盘满"), entries.map { it.message })
    }

    @Test
    fun `批级失败另起一条同batchId`() {
        val batch = ModImportBatchOutcome(
            items = listOf(
                ModImportBatchOutcome.Item(
                    "第1个.zip",
                    ModImportOutcome.Failed(ModImportFailureKind.COMPILE, "坏"),
                ),
            ),
            batchFailure = ModImportOutcome.Failed(ModImportFailureKind.UNEXPECTED, "循环崩了"),
        )
        val entries = ModFailureRecording.entriesForImportEvent(
            ModImportEvent.BatchImportFinished(batch, report), meta("MIGRATE", 222L),
        )
        assertEquals(2, entries.size)
        assertEquals(setOf("batch-222"), entries.map { it.batchId }.toSet())
        assertNotNull(entries.first { it.message == "循环崩了" })
    }

    @Test
    fun `成功与进度事件不出账`() {
        val ok = ModImportEvent.ImportSucceeded(importedDetail(), report)
        assertEquals(emptyList<ModFailureEntry>(), ModFailureRecording.entriesForImportEvent(ok, meta()))
        assertEquals(
            emptyList<ModFailureEntry>(),
            ModFailureRecording.entriesForImportEvent(ModImportEvent.ImportStarted(1), meta("UNPACK")),
        )
    }

    @Test
    fun `市场桥——Ok不上账其余失败态各一条`() {
        val bridgeMeta = meta(ModFailureRecording.MARKET_BRIDGE)
        assertNull(
            ModFailureRecording.entryForMarketBridge(
                "包", MarketBridgeOutcome.Ok("kojo-x", importedDetail()), bridgeMeta,
            ),
        )
        val notFound = ModFailureRecording.entryForMarketBridge("包", MarketBridgeOutcome.NotFound, bridgeMeta)
        assertNotNull(notFound)
        assertEquals(ModFailureRecording.MARKET_BRIDGE, notFound!!.kind)
        assertEquals(ModFailureRecording.MARKET_BRIDGE, notFound.stage)
        assertNotNull(
            ModFailureRecording.entryForMarketBridge("包", MarketBridgeOutcome.EmptyPack, bridgeMeta),
        )
        assertNotNull(
            ModFailureRecording.entryForMarketBridge(
                "包",
                MarketBridgeOutcome.ImportFailed(
                    ModImportOutcome.Failed(ModImportFailureKind.STORAGE, "盘满"),
                ),
                bridgeMeta,
            ),
        )
        val ledger = ModFailureRecording.entryForMarketBridge(
            "包", MarketBridgeOutcome.LedgerFailed("台账坏"), bridgeMeta,
        )
        assertNotNull(ledger)
        assertEquals("台账坏", ledger!!.message)
    }

    private fun importedDetail() = ImportedPatchDetail(
        patchFileName = "kojo-x.erbm",
        functionCount = 1,
        instructionCount = 1,
        entryFunction = "F",
        sourceFileNames = listOf("a.ERB"),
        parseWarnings = emptyList(),
    )
}
