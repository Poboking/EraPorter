package com.eratw.port.android

import com.eratw.port.core.save.SaveDiagnostics
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-2 崩溃原子性的正证：进程在提交中途被杀后，下次启动把盘面收敛成**完整旧版**或**完整新版**。
 *
 * 注入形态：现有 `move` 缝只能模拟「抛异常 ⇒ 走回滚」，模拟不了「进程停住、回滚代码不执行」。
 * 所以这里直接**手工构造崩溃盘面**（跳过 commit 的回滚分支），再调 [ModArtifactJournal.replayPending]。
 * 回放只看盘面与 journal、不看内存态，与真杀进程后的重启等价。
 *
 * 断言口径：崩溃前后「包可用性」必须等价——要么四件全是旧版字节，要么四件全是新版字节；
 * 不允许出现「缺件」「新旧混合」「只有 .bak 没有正式名」。
 */
class ModArtifactJournalReplayTest {

    private fun tempDir(): File = Files.createTempDirectory("rt2-journal").toFile()

    private fun plainMove(source: File, target: File) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun writeAll(dir: File, contents: Map<String, String>) {
        for ((name, text) in contents) File(dir, name).writeText(text)
    }

    private fun readAll(dir: File, names: List<String>): Map<String, String?> =
        names.associateWith { name -> File(dir, name).takeIf { it.isFile }?.readText() }

    private fun leftovers(dir: File): List<String> = dir.listFiles().orEmpty()
        .map { it.name }
        .filter { it.endsWith(".tmp") || it.endsWith(".bak") }

    private val names = listOf("a.sources", "b.sources.sha256", "c.manifest", "d.erbm")
    private val oldContents = mapOf(
        "a.sources" to "OLD-A",
        "b.sources.sha256" to "OLD-B",
        "c.manifest" to "OLD-C",
        "d.erbm" to "OLD-D",
    )
    private val newContents = mapOf(
        "a.sources" to "NEW-A",
        "b.sources.sha256" to "NEW-B",
        "c.manifest" to "NEW-C",
        "d.erbm" to "NEW-D",
    )

    /** 按 commit 的真实写序造一份 BEGIN journal，并返回它（模拟「BEGIN 已落盘」）。 */
    private fun beginJournal(dir: File): File {
        val entries = names.map { name ->
            ModArtifactJournal.Entry(name, "$name.1234.bak", hadOld = File(dir, name).exists())
        }
        return ModArtifactJournal.write(dir, ModArtifactJournal.Record(ModArtifactJournal.STATE_BEGIN, entries))
    }

    // ------------------------------------------------------------------
    // 1. 缺口 A：旧件已搬成 .bak、正式名被搬空、还没开始切换 ⇒ 回滚到完整旧版
    // ------------------------------------------------------------------

    @Test
    fun `备份后被杀——回放把旧件全部搬回 盘面等于完整旧版`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = beginJournal(dir)
            // 造崩溃盘面：全部旧件已改 .bak（正式名缺失），新件 tmp 已在场但一件都没切。
            for (name in names) {
                File(dir, name).renameTo(File(dir, "$name.1234.bak"))
                File(dir, "$name.9999.tmp").writeText(newContents.getValue(name))
            }

            val resolved = ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("应回放一份 journal", 1, resolved)
            assertEquals("四件必须全是旧版", oldContents, readAll(dir, names))
            assertEquals("正式名之外不得留 .tmp/.bak", emptyList<String>(), leftovers(dir))
            assertFalse("journal 收口后必须删掉", journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 2. 缺口 B：部分新件已切、部分未切 ⇒ 回滚后仍是完整旧版（不允许新旧混合）
    // ------------------------------------------------------------------

    @Test
    fun `切换中途被杀——回放摘掉已切新件 盘面回到完整旧版`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))
            // 前两件已切新、后两件还没切（容器最后写 ⇒ 真实崩溃最常见的就是缺 erbm）。
            for ((index, name) in names.withIndex()) {
                if (index < 2) File(dir, name).writeText(newContents.getValue(name))
                File(dir, "$name.9999.tmp").writeText(newContents.getValue(name))
            }

            ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("部分切换也必须回到完整旧版", oldContents, readAll(dir, names))
            assertEquals(emptyList<String>(), leftovers(dir))
            assertFalse(journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 3. 缺口 C：全部换名完成但 COMMIT 未写 ⇒ 仍按 BEGIN 回滚（判据封闭，绝不产出半成品）
    // ------------------------------------------------------------------

    @Test
    fun `切换完成但未写COMMIT——按BEGIN回滚 仍是完整旧版`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = beginJournal(dir)
            for (name in names) {
                File(dir, name).renameTo(File(dir, "$name.1234.bak"))
                File(dir, name).writeText(newContents.getValue(name))
            }

            ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("无 COMMIT 就不可前滚，必须回到旧版", oldContents, readAll(dir, names))
            assertEquals(emptyList<String>(), leftovers(dir))
            assertFalse(journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 4. COMMIT 已写 ⇒ 前滚：保留新版、清掉备份，不再回滚
    // ------------------------------------------------------------------

    @Test
    fun `COMMIT已写——回放前滚保留新版并清备份`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, newContents)
            val entries = names.map { name ->
                ModArtifactJournal.Entry(name, "$name.1234.bak", hadOld = true)
            }
            val journal = ModArtifactJournal.write(
                dir,
                ModArtifactJournal.Record(ModArtifactJournal.STATE_COMMIT, entries),
            )
            for (name in names) File(dir, "$name.1234.bak").writeText(oldContents.getValue(name))

            ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("COMMIT 之后必须保留新版", newContents, readAll(dir, names))
            assertEquals("备份必须被清掉", emptyList<String>(), leftovers(dir))
            assertFalse(journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 5. 新包崩溃（提交前本就没有旧件）⇒ 回滚后盘上必须一件不剩，不留半成品
    // ------------------------------------------------------------------

    @Test
    fun `新包备份后被杀——回放后盘上一件不剩`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            val journal = beginJournal(dir)
            // 新包：hadOld 全 false；盘面只有 tmp 与个别已切的新件。
            for ((index, name) in names.withIndex()) {
                if (index == 0) File(dir, name).writeText(newContents.getValue(name))
                File(dir, "$name.9999.tmp").writeText(newContents.getValue(name))
            }

            ModArtifactJournal.replayPending(dir, ::plainMove)

            for (name in names) assertFalse("新包回滚后不得留正式名：$name", File(dir, name).exists())
            assertEquals("也不得留 tmp/bak", emptyList<String>(), leftovers(dir))
            assertFalse(journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 6. 正常提交不留 journal（收口路径必须删干净）
    // ------------------------------------------------------------------

    @Test
    fun `正常提交成功——盘上不留 journal 与残留`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            ModArtifactTransaction.commit(
                dir,
                names.map { name -> ArtifactPiece(name, newContents.getValue(name).toByteArray()) },
            )

            assertEquals(newContents, readAll(dir, names))
            assertEquals(emptyList<String>(), leftovers(dir))
            assertFalse(
                "正常收口后不得留 journal：${dir.list()?.toList()}",
                ModArtifactJournal.hasPending(dir),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 7. 正常提交失败（切换中抛错）也不留 journal：回滚已执行，BEGIN 语义作废
    // ------------------------------------------------------------------

    @Test
    fun `提交中途抛错——回滚后不留 journal`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val failure = runCatching {
                ModArtifactTransaction.commit(
                    dir,
                    names.map { name -> ArtifactPiece(name, newContents.getValue(name).toByteArray()) },
                    move = { source, target ->
                        if (source.name.endsWith(".tmp") && target.name == "d.erbm") {
                            throw IOException("注入：第四件换名失败")
                        }
                        plainMove(source, target)
                    },
                )
            }.exceptionOrNull()

            assertTrue("注入点必须抛出：$failure", failure is IOException)
            assertEquals("回滚后必须是完整旧版", oldContents, readAll(dir, names))
            assertFalse("失败收口后也不得留 journal", ModArtifactJournal.hasPending(dir))
            assertEquals(emptyList<String>(), leftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 8. journal 不可解析 ⇒ 按「未开始提交」处置：盘面零改动、journal 删掉
    // ------------------------------------------------------------------

    @Test
    fun `journal不可解析——盘面零改动且日志被清掉`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = File(dir, ModArtifactJournal.JOURNAL_PREFIX + "deadbeefdeadbeef.journal")
            journal.writeText("这不是合法 journal")

            ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("旧件一个字节都不许动", oldContents, readAll(dir, names))
            assertFalse("坏日志要清掉，否则残留 GC 永久保守", journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 9. 反向证明：摘掉回放恢复支 ⇒ 崩溃盘面必须留在半成品态
    // ------------------------------------------------------------------

    @Test
    fun `反向证明——不回放时崩溃盘面就是半成品`() {
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))

            // 不回放：正是修复前的现场 —— 正式名全缺、只剩 .bak。
            for (name in names) {
                assertFalse("不回放时正式名缺失（=启动砖化来源）：$name", File(dir, name).exists())
            }
            assertTrue("旧字节只存在于 .bak", File(dir, "d.erbm.1234.bak").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 10. 回放幂等（组长裁定 ①）：回放中途抛异常被杀 ⇒ 下次启动从同一盘面重跑，收敛到同一结论
    // ------------------------------------------------------------------

    @Test
    fun `回放中途异常——重入仍收敛到完整旧版`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))
            // 前两件已被「上一轮回放」搬回，后两件还只有 .bak（=回放到一半被杀的盘面）。
            for (name in names.take(2)) File(dir, "$name.1234.bak").renameTo(File(dir, name))

            // 本轮回放在第二件之后抛错：模拟再次被杀。回放整体不抛（恢复路径不许把启动带崩），
            // 但**搬回失败必须让整份判失败**、journal 留在盘上——否则旧件就永久丢了。
            var calls = 0
            val resolvedFirst = ModArtifactJournal.replayPending(dir) { source, target ->
                calls++
                if (calls == 2) throw IOException("注入：回放中途再次被杀")
                plainMove(source, target)
            }
            assertTrue("注入点必须被执行到：$calls", calls >= 2)
            assertEquals("中途失败的那份不算收口", 0, resolvedFirst)
            assertTrue("失败后 journal 必须保留待重试", journal.exists())

            // 重入：同一盘面再回放一次，必须收敛到完整旧版。
            val resolvedSecond = ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("重入应补完这一份", 1, resolvedSecond)
            assertEquals("重入后必须仍是完整旧版", oldContents, readAll(dir, names))
            assertEquals("不得留 tmp/bak", emptyList<String>(), leftovers(dir))
            assertFalse("journal 必须收口", journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `回放中途被杀且journal仍在——重入收敛到完整旧版`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            val journal = beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))
            for (name in names.take(2)) File(dir, "$name.1234.bak").renameTo(File(dir, name))
            // 直接模拟「回放到一半被杀」：journal 原样留着，盘面是混合态。
            assertTrue(journal.exists())

            val resolved = ModArtifactJournal.replayPending(dir, ::plainMove)

            assertEquals("重入应补完这一份", 1, resolved)
            assertEquals("必须收敛到完整旧版", oldContents, readAll(dir, names))
            assertEquals(emptyList<String>(), leftovers(dir))
            assertFalse(journal.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `同一盘面回放两次——第二次为空操作 结论不变`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))

            val first = ModArtifactJournal.replayPending(dir, ::plainMove)
            val afterFirst = readAll(dir, names)
            val second = ModArtifactJournal.replayPending(dir, ::plainMove)
            val afterSecond = readAll(dir, names)

            assertEquals("第一次应回放一份", 1, first)
            assertEquals("journal 已收口，第二次应为空操作", 0, second)
            assertEquals("第二次不得改变盘面", afterFirst, afterSecond)
            assertEquals(oldContents, afterSecond)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 11. 回滚可观测（组长裁定 ②）：MOD_TX 诊断必须说清哪几件、状态、恢复成什么
    // ------------------------------------------------------------------

    @Test
    fun `回滚留MOD_TX诊断——点名成员与恢复结论`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, oldContents)
            beginJournal(dir)
            for (name in names) File(dir, name).renameTo(File(dir, "$name.1234.bak"))

            ModArtifactJournal.replayPending(dir, ::plainMove)

            val notes = SaveDiagnostics.snapshot().filter { it.contains("MOD_TX") }
            assertTrue("回滚必须留 MOD_TX 痕：$notes", notes.isNotEmpty())
            val joined = notes.joinToString("\n")
            for (name in names) assertTrue("诊断要点名成员 $name：$joined", joined.contains(name))
            assertTrue("诊断要写明是 BEGIN 状态：$joined", joined.contains("journal=BEGIN"))
            assertTrue("诊断要写明恢复成完整旧版：$joined", joined.contains("完整旧版"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `新包回滚留诊断——明确说出等于包不存在`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            // 新包：提交前一件都不存在（hadOld 全 false）。
            beginJournal(dir)
            for ((index, name) in names.withIndex()) {
                if (index < 2) File(dir, name).writeText(newContents.getValue(name))
                File(dir, "$name.9999.tmp").writeText(newContents.getValue(name))
            }

            ModArtifactJournal.replayPending(dir, ::plainMove)

            val joined = SaveDiagnostics.snapshot().filter { it.contains("MOD_TX") }.joinToString("\n")
            assertTrue("新包回滚必须明说等于包不存在：$joined", joined.contains("等于包不存在"))
            for (name in names) assertFalse("新包回滚后不得留正式名：$name", File(dir, name).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `前滚留诊断——与回滚在日志面可区分`() {
        SaveDiagnostics.clear()
        val dir = tempDir()
        try {
            writeAll(dir, newContents)
            val entries = names.map { name ->
                ModArtifactJournal.Entry(name, "$name.1234.bak", hadOld = true)
            }
            ModArtifactJournal.write(dir, ModArtifactJournal.Record(ModArtifactJournal.STATE_COMMIT, entries))
            for (name in names) File(dir, "$name.1234.bak").writeText(oldContents.getValue(name))

            ModArtifactJournal.replayPending(dir, ::plainMove)

            val joined = SaveDiagnostics.snapshot().filter { it.contains("MOD_TX") }.joinToString("\n")
            assertTrue("前滚要写明是 COMMIT：$joined", joined.contains("journal=COMMIT"))
            assertTrue("前滚要写明保留新版：$joined", joined.contains("保留新版"))
            assertFalse("前滚文案不得与回滚混淆：$joined", joined.contains("完整旧版"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
