package com.eratw.port.android

import com.eratw.port.android.market.MarketBridgeOutcome
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** B5 收尾的旁路性：台账写/读失败只诊断、不抛、不盖玩家失败面（纯 JVM）。 */
class ModFailureRecorderTest {

    private fun meta(stage: String = "COMPILE", atMs: Long = 2L) =
        FailureMeta(stage = stage, elapsedMs = 1L, version = "v", atMs = atMs)

    @Test
    fun `台账写不进去时recordSaf不抛且只留诊断`() {
        val dir = Files.createTempDirectory("eratw-recorder").toFile()
        try {
            val blocked = File(dir, "f.jsonl")
            blocked.mkdirs() // 目标路径是目录 ⇒ appendText 必失败
            val diagnostics = ArrayList<String>()
            val recorder = ModFailureRecorder(ModFailureLedger(blocked), "v") { msg, _ -> diagnostics += msg }
            val event = ModImportEvent.ImportFailed(ModImportFailureKind.COMPILE, "编译原话", fixtureReport())
            // 不抛即通过（玩家失败面由调用方照常上屏，不受记账失败影响）。
            recorder.recordSaf(event, meta(), "口上.zip")
            assertEquals(listOf("失败台账写入被跳过"), diagnostics)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `台账不在位时recent回空表且不报诊断`() {
        val dir = Files.createTempDirectory("eratw-recorder").toFile()
        try {
            // 台账文件不在位是正常态（首次失败前），readAll 直接空表、不算错误、不报诊断。
            val diagnostics = ArrayList<String>()
            val recorder = ModFailureRecorder(
                ModFailureLedger(File(dir, "f.jsonl")), "v",
            ) { msg, _ -> diagnostics += msg }
            assertTrue(recorder.recent(5).isEmpty())
            assertTrue("空台账不该报诊断：$diagnostics", diagnostics.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `正常写入后recent读回——接线端到端`() {
        val dir = Files.createTempDirectory("eratw-recorder").toFile()
        try {
            val recorder = ModFailureRecorder(ModFailureLedger(File(dir, "f.jsonl")), "v")
            val batch = ModImportBatchOutcome(
                items = listOf(
                    ModImportBatchOutcome.Item(
                        "坏.zip",
                        ModImportOutcome.Failed(ModImportFailureKind.STORAGE, "盘满"),
                    ),
                ),
            )
            recorder.recordSaf(ModImportEvent.BatchImportFinished(batch, fixtureReport()), meta("WRITE", 7L), "")
            recorder.recordMarket("市场包", MarketBridgeOutcome.NotFound, meta("MARKET_BRIDGE", 8L))
            val recent = recorder.recent(10)
            assertEquals(2, recent.size)
            assertTrue(recent.any { it.packageName == "坏.zip" && it.kind == "STORAGE" })
            assertTrue(recent.any { it.packageName == "市场包" && it.kind == "MARKET_BRIDGE" })
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun fixtureReport() = ModPatchReportSnapshot(
        emptyList(), emptyList(), emptyList(), false, emptyList(),
    )
}
