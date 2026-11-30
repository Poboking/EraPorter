package com.eratw.port.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * B5 失败台账本体（纯 JVM，无 Android）：
 * - 写读往返、recent 倒序、message 全文不截断（含引号/换行/中文）；
 * - 坏行整行跳过自愈；
 * - 条数上限 / 字节上限轮转（丢最旧、文件不超上限）；
 * - 并发单写者（两线程各写 N 条 ⇒ 2N 行、无半行无丢行）；
 * - 旁路性：台账写失败抛 IOException（调用方才吞，本类不吞）。
 *
 * 反向证明：把 needsCompact 恒 false ⇒ 上限用例红。
 */
class ModFailureLedgerTest {

    private fun tempDir(): File = Files.createTempDirectory("eratw-fail-ledger").toFile()

    private fun entry(
        name: String,
        kind: String = "COMPILE",
        at: Long = 1L,
        batch: String? = null,
        message: String = "编译失败",
    ) = ModFailureEntry(kind, "COMPILE", name, batch, 10L, at, "0.2.486", message)

    @Test
    fun `写读往返——字段逐项相等 message 全文不截断`() {
        val dir = tempDir()
        try {
            val ledger = ModFailureLedger(File(dir, "f.jsonl"))
            val msg = "解析失败：src/A.ERB:12\n含\"引号\"与\\反斜杠与中文"
            ledger.record(entry("包.zip", message = msg))
            val one = ledger.all().single()
            assertEquals("COMPILE", one.kind)
            assertEquals("COMPILE", one.stage)
            assertEquals("包.zip", one.packageName)
            assertNull(one.batchId)
            assertEquals(10L, one.elapsedMs)
            assertEquals(1L, one.atMs)
            assertEquals("0.2.486", one.version)
            assertEquals(msg, one.message)
            dir.deleteRecursively()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `recent——最新在前且限量`() {
        val dir = tempDir()
        try {
            val ledger = ModFailureLedger(File(dir, "f.jsonl"))
            for (i in 1..5) ledger.record(entry("包$i.zip", at = i.toLong()))
            assertEquals(listOf(5L, 4L, 3L), ledger.recent(3).map { it.atMs })
            assertEquals(5, ledger.all().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `坏行自愈——非JSON缺键重复键整行跳过`() {
        val dir = tempDir()
        try {
            val file = File(dir, "f.jsonl")
            val ledger = ModFailureLedger(file)
            ledger.record(entry("好包.zip", at = 1L))
            val good = file.readText().lineSequence().first()
            file.writeText(
                listOf(
                    "not json",
                    good.replace("\"kind\"", "\"dup\"").replace("\"stage\"", "\"kind\""), // 缺 stage + 重复 kind
                    good,
                    "",
                ).joinToString("\n") + "\n",
                Charsets.UTF_8,
            )
            val all = ledger.all()
            assertEquals("读侧跳过坏行：", 1, all.size)
            assertEquals("好包.zip", all.first().packageName)
            // 坏行只在 compact 时自愈：小上限 ledger 写第 3 条触发整文件重写，坏行不写回。
            val compacting = ModFailureLedger(file, maxRecords = 2, maxBytes = 1_000_000L)
            compacting.record(entry("新包.zip", at = 2L))
            compacting.record(entry("更新的包.zip", at = 3L)) // 第 3 条越上限 ⇒ compact 丢最旧 + 清坏行
            assertFalse("compact 时坏行一并自愈", file.readText().contains("not json"))
            assertEquals(2, compacting.all().size)
            assertTrue("最新在", compacting.all().any { it.packageName == "更新的包.zip" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `条数上限——写第N加1条时最旧被丢`() {
        val dir = tempDir()
        try {
            val ledger = ModFailureLedger(File(dir, "f.jsonl"), maxRecords = 3, maxBytes = 1_000_000L)
            for (i in 1..4) ledger.record(entry("包$i.zip", at = i.toLong()))
            val all = ledger.all()
            assertEquals(3, all.size)
            assertEquals(listOf(2L, 3L, 4L), all.map { it.atMs })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `字节上限——文件不超上限且最旧先丢`() {
        val dir = tempDir()
        try {
            val file = File(dir, "f.jsonl")
            // 每条编码约 130 字节；上限给 300 字节 ⇒ 约留 2 条。
            val ledger = ModFailureLedger(file, maxRecords = 500, maxBytes = 300L)
            for (i in 1..6) ledger.record(entry("包$i.zip", at = i.toLong(), message = "x".repeat(40)))
            assertTrue("文件必须不超字节上限", file.length() <= 300L)
            val all = ledger.all()
            assertTrue("最旧必须被丢", all.none { it.atMs == 1L })
            assertTrue("最新必须在", all.any { it.atMs == 6L })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `批量按项——同批多行共享batchId且各自包名`() {
        val dir = tempDir()
        try {
            val ledger = ModFailureLedger(File(dir, "f.jsonl"))
            ledger.record(entry("第2个.zip", batch = "batch-1", at = 2L))
            ledger.record(entry("第3个.zip", batch = "batch-1", at = 3L))
            val batch = ledger.all()
            assertEquals(2, batch.size)
            assertEquals(setOf("batch-1"), batch.map { it.batchId }.toSet())
            assertEquals(listOf("第2个.zip", "第3个.zip"), batch.map { it.packageName })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `并发单写者——两线程各写N条无丢行无半行`() {
        val dir = tempDir()
        try {
            val ledger = ModFailureLedger(File(dir, "f.jsonl"))
            val n = 20
            val start = CountDownLatch(1)
            val done = CountDownLatch(2)
            val errors = ArrayList<Throwable>()
            val threads = listOf("A", "B").map { tag ->
                Thread({
                    try {
                        start.await()
                        for (i in 1..n) ledger.record(entry("$tag-$i.zip", at = i.toLong()))
                    } catch (t: Throwable) {
                        synchronized(errors) { errors += t }
                    } finally {
                        done.countDown()
                    }
                }, "ledger-writer-$tag")
            }
            threads.forEach { it.start() }
            start.countDown()
            done.await()
            assertTrue("并发写不应抛：$errors", errors.isEmpty())
            val all = ledger.all()
            assertEquals("两线程各 $n 条 ⇒ 2N 行，无丢行", 2 * n, all.size)
            val expectedNames = (1..n).flatMap { listOf("A-$it.zip", "B-$it.zip") }.toSet()
            assertEquals("无重复包名（无半行/串写）", expectedNames, all.map { it.packageName }.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `旁路性——台账写不进去时抛IOException由调用方吞`() {
        val dir = tempDir()
        try {
            val blocker = File(dir, "f.jsonl")
            blocker.mkdirs() // 目标路径是目录 ⇒ appendText 必失败
            val ledger = ModFailureLedger(blocker)
            try {
                ledger.record(entry("包.zip"))
                fail("台账写失败必须抛，由调用方按旁路语义吞")
            } catch (e: IOException) {
                assertNotNull(e.message)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
