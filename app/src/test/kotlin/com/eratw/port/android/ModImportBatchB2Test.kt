package com.eratw.port.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2 批量体验的判据面（纯 JVM，不碰 Compose）：
 *
 * 1. **批次级进度 N/M**：runner 每项**开跑前**报一次「第 i 个 / 共 M 个」，且该读数只在进行态生效
 *    （结果页不许被迟到的批次读数改写成「进行中」）；
 * 2. **单项重试**：只有「失败项 + 入参还在」才放行（[modImportBatchRetryOf] 是唯一放行口）；
 * 3. **逐项失败全文可复制**：复制的是这一包的**全文**（含 `文件:行`）与项名，不是上屏那段 200 字
 *    截断；上屏投影保留全文与项下标；
 * 4. **载荷纪律**：成功项不留入参字节；结果页关掉时整批重试载荷一起丢，计数与结论保留。
 */
class ModImportBatchB2Test {

    private val payload = "x".toByteArray()

    private fun item(
        name: String,
        outcome: ModImportOutcome,
        retry: List<PickedModFile>? = null,
    ): ModImportBatchOutcome.Item = ModImportBatchOutcome.Item(zipName = name, outcome = outcome, retryPicked = retry)

    private fun failed(message: String): ModImportOutcome =
        ModImportOutcome.Failed(ModImportFailureKind.COMPILE, message)

    private fun succeeded(): ModImportOutcome = ModImportOutcome.Imported(
        ImportedPatchDetail(
            patchFileName = "KOJO_a.erbm",
            functionCount = 1,
            instructionCount = 2,
            entryFunction = "B_HELLO",
            sourceFileNames = listOf("A.ERB"),
            parseWarnings = emptyList(),
        ),
    )

    // ------------------------------------------------------------------
    // ① 批次级进度 N/M
    // ------------------------------------------------------------------

    @Test
    fun `批次级进度在每项开跑前报 1 到 N`() {
        val seen = ArrayList<Pair<Int, Int>>()
        val reportedBeforeRun = ArrayList<Int>()
        ModImportBatchRunner.run(
            groups = listOf(
                listOf(PickedModFile("A.zip", payload)),
                listOf(PickedModFile("B.zip", payload)),
                listOf(PickedModFile("C.zip", payload)),
            ),
            copy = ModImportCopy.ZH,
            importOne = { group ->
                // 报进度必须发生在本项动手**之前**：跑到第 k 项时应当已经报过 k 发。
                reportedBeforeRun += seen.size
                if (group.single().displayName == "C.zip") failed("bad") else succeeded()
            },
            unexpected = { ModImportOutcome.Failed(ModImportFailureKind.UNEXPECTED, it.message ?: "x") },
            onItemStarted = { index, total -> seen += index to total },
        )
        assertEquals("三项一批应当报 (1,3)(2,3)(3,3)", listOf(1 to 3, 2 to 3, 3 to 3), seen)
        assertEquals("每项开跑时都恰好已经报了「它自己这一发」", listOf(1, 2, 3), reportedBeforeRun)
    }

    @Test
    fun `批次进度只在进行态生效`() {
        val importing = ModImportUiState.Importing(3, "编译中", null)
        val progressed = ModImportUiReducer.reduce(importing, ModImportEvent.BatchItemStarted(2, 3))
        assertEquals(2, (progressed as ModImportUiState.Importing).batchIndex)
        assertEquals(3, progressed.batchTotal)

        val done = ModImportUiState.BatchFinished(ModImportBatchOutcome(items = emptyList()), null)
        val after = ModImportUiReducer.reduce(done, ModImportEvent.BatchItemStarted(2, 3))
        assertTrue("迟到批次读数不许把结果页改回进行中", after is ModImportUiState.BatchFinished)
    }

    // ------------------------------------------------------------------
    // ② 单项重试：唯一放行口
    // ------------------------------------------------------------------

    @Test
    fun `重试判定只放行失败项且有入参`() {
        val outcome = ModImportBatchOutcome(
            items = listOf(
                item("A.zip", succeeded()),
                item("B.zip", failed("编译失败：B.ERB:7"), retry = listOf(PickedModFile("B.ERB", payload))),
                item("C.zip", failed("入参已释放"), retry = null),
                item("D.zip", failed("空入参"), retry = emptyList()),
            ),
        )
        assertEquals("失败项 + 入参在 ⇒ 放行", 1, modImportBatchRetryOf(outcome, 1)?.size)
        assertNull("成功项不给重试", modImportBatchRetryOf(outcome, 0))
        assertNull("入参已释放不给重试", modImportBatchRetryOf(outcome, 2))
        assertNull("空入参不给重试", modImportBatchRetryOf(outcome, 3))
        assertNull("下标越界不给重试", modImportBatchRetryOf(outcome, 9))
    }

    @Test
    fun `只有失败项留重试入参字节`() {
        val outcome = ModImportBatchRunner.run(
            groups = listOf(listOf(PickedModFile("ok.zip", payload)), listOf(PickedModFile("bad.zip", payload))),
            copy = ModImportCopy.ZH,
            importOne = { group -> if (group.single().displayName == "bad.zip") failed("bad") else succeeded() },
            unexpected = { ModImportOutcome.Failed(ModImportFailureKind.UNEXPECTED, it.message ?: "x") },
        )
        assertNull("成功项跑完即放掉载荷", outcome.items[0].retryPicked)
        assertEquals("失败项留着载荷", 1, outcome.items[1].retryPicked?.size)
    }

    // ------------------------------------------------------------------
    // ③ 逐项失败全文可复制
    // ------------------------------------------------------------------

    @Test
    fun `单项报告复制的是这一包的全文与项名`() {
        val message = "补丁编译失败：B.ERB:12 未定义函数 FOO"
        val text = modImportBatchItemReportText(item("B.zip", failed(message)), ModImportCopy.ZH, 0L)
            ?: throw AssertionError("失败项必须有可复制的报告")
        assertTrue("报告要点名是哪一包：$text", text.contains("B.zip"))
        assertTrue("报告要带 文件:行：$text", text.contains("B.ERB:12"))
        assertTrue("报告要带失败全文：$text", text.contains(message))
        assertNull("成功项没有报告可复制", modImportBatchItemReportText(item("A.zip", succeeded()), ModImportCopy.ZH, 0L))
    }

    @Test
    fun `失败行上屏截断但保留全文与项下标`() {
        val full = "第".repeat(400) + "B.ERB:99"
        val outcome = ModImportBatchOutcome(items = listOf(item("B.zip", failed(full))))
        val line = modImportBatchResultDisplayLines(outcome)
            .filterIsInstance<ModImportBatchResultLine.Failed>()
            .single()
        assertEquals("行要能回指到项本身（展开/复制/重试都靠它）", 0, line.itemIndex)
        assertTrue("上屏那行仍是截断形（单行 200 字）", line.message.length <= 200)
        assertEquals("全文一字不丢（展开与复制都用它）", full, line.fullMessage)
    }

    @Test
    fun `三十包批次可定位首个失败包并复制文件行号`() {
        // 判据原话：30 包批次可定位首个失败包并复制「文件:行号」。
        val items = (1..30).map { n ->
            if (n == 7) {
                item(
                    name = "bad$n.zip",
                    outcome = failed("补丁编译失败：bad$n.ERB:12 未定义函数 FOO"),
                    retry = listOf(PickedModFile("bad$n.ERB", payload)),
                )
            } else {
                item("ok$n.zip", succeeded())
            }
        }
        val outcome = ModImportBatchOutcome(items = items)
        val firstFailed = modImportBatchResultDisplayLines(outcome)
            .filterIsInstance<ModImportBatchResultLine.Failed>()
            .first()
        assertEquals("首个失败包 = 选中序第 7 项（下标 6）", 6, firstFailed.itemIndex)
        assertEquals("行上点名的是第 7 包", "bad7.zip", firstFailed.zipName)

        val report = modImportBatchItemReportText(outcome.items[6], ModImportCopy.ZH, 0L)
            ?: throw AssertionError("首个失败包必须有可复制的报告")
        assertTrue("报告带 文件:行号：$report", report.contains("bad7.ERB:12"))
        assertTrue("报告带包名：$report", report.contains("bad7.zip"))
        assertEquals("该包可重试", 1, modImportBatchRetryOf(outcome, 6)?.size)
    }

    // ------------------------------------------------------------------
    // ④ 载荷纪律
    // ------------------------------------------------------------------

    @Test
    fun `关掉覆盖层丢重试载荷但保留计数与结论`() {
        val outcome = ModImportBatchOutcome(
            items = listOf(
                item("A.zip", succeeded()),
                item("B.zip", failed("bad"), retry = listOf(PickedModFile("B.ERB", payload))),
            ),
        )
        val stripped = ModImportUiState.BatchFinished(outcome, null)
            .withoutRetryPayloads() as ModImportUiState.BatchFinished
        assertNull("关页后不许留整包字节", stripped.outcome.items[1].retryPicked)
        assertEquals("计数不丢", 1, stripped.outcome.succeededCount)
        assertEquals("结论不丢", 1, stripped.outcome.failedCount)
        assertEquals("项序不丢", listOf("A.zip", "B.zip"), stripped.outcome.items.map { it.zipName })
    }
}
