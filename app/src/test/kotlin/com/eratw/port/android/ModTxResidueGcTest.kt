package com.eratw.port.android

import com.eratw.port.core.save.SaveDiagnostics
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-2 的第二半：事务过程残留（`<成员名>.<nano>.tmp` / `.bak`）的回收判据。
 *
 * 与资源面残留（`.assets.tmp-<nano>`）**形状不同**，故单独一张表、单独一条判据；这里钉四件事：
 * 1. 正式成员在场 + 过了时间窗 ⇒ 残留被清并留 `MOD_PKG_GC` 痕；
 * 2. 正式成员**不在场** ⇒ 残留一律保留（`.bak` 可能是旧版唯一副本，删了就是销毁可恢复的包）；
 * 3. 名字形状不封闭（无 nano / nano 非数字 / 非成员后缀）⇒ 一律不碰；
 * 4. 目录里还有未收口 journal ⇒ 整轮跳过（回放没成功的现场不当垃圾清）。
 */
class ModTxResidueGcTest {

    private fun tempRoot(): File = Files.createTempDirectory("mod-tx-residue").toFile()

    private fun mods(root: File): File = File(root, "mods").apply { mkdirs() }

    private fun rt2(root: File): File = File(root, "mods/rt2").apply { mkdirs() }

    private fun age(file: File): File = file.apply {
        setLastModified(System.currentTimeMillis() - ModPackageInventory.RESIDUE_GC_MIN_AGE_MILLIS - 60_000L)
    }

    private val packageId = "kojo-a1b2c3d4"

    private fun memberNames(): List<String> = ModPackageInventory.memberNames(packageId)

    /**
     * 造一个**完整包**（全部成员文件在场）。
     *
     * 必须完整：只有 `.sources` 的包会被 [ModPackageInventory.orphanishReason] 判成「缺容器与 manifest」
     * 的半成品并整套清掉，那样测的就不是残留清理而是孤儿判据了。
     */
    private fun livePackage(dir: File) {
        for (name in memberNames()) File(dir, name).writeText("LIVE")
    }

    private fun notesFor(name: String): List<String> =
        SaveDiagnostics.snapshot().filter { it.contains("MOD_PKG_GC") && it.contains(name) }

    // ------------------------------------------------------------------
    // 1. 正式成员在场 + 老残留 ⇒ 清掉并留痕
    // ------------------------------------------------------------------

    @Test
    fun `正式成员在场时——事务tmp与bak残留被清并留痕`() {
        SaveDiagnostics.clear()
        val root = tempRoot()
        val dir = rt2(root)
        livePackage(dir)
        val member = memberNames().first()
        val tmp = age(File(dir, "$member.111.tmp").apply { writeText("t") })
        val bak = age(File(dir, "$member.222.bak").apply { writeText("b") })

        ModPackageInventory.gcOrphans(dir, mods(root))

        assertFalse("tmp 残留应被清：$tmp", tmp.exists())
        assertFalse("bak 残留应被清：$bak", bak.exists())
        assertTrue("正式成员必须保留", File(dir, member).isFile)
        assertTrue("每件被清残留都要留痕：${notesFor(tmp.name)}", notesFor(tmp.name).isNotEmpty())
    }

    // ------------------------------------------------------------------
    // 2. 正式成员不在场 ⇒ 残留必须保留（安全线）
    // ------------------------------------------------------------------

    @Test
    fun `正式成员缺失时——事务残留一律保留`() {
        SaveDiagnostics.clear()
        val root = tempRoot()
        val dir = rt2(root)
        val member = memberNames().first()
        val bak = age(File(dir, "$member.333.bak").apply { writeText("ONLY-COPY") })
        val tmp = age(File(dir, "$member.444.tmp").apply { writeText("t") })

        ModPackageInventory.gcOrphans(dir, mods(root))

        assertTrue("正式名缺失时 .bak 可能是旧版唯一副本，必须保留", bak.isFile)
        assertTrue("tmp 同理保留（不碰不可判定现场）", tmp.isFile)
        assertTrue("不该留删除痕：${SaveDiagnostics.snapshot()}", notesFor(bak.name).isEmpty())
    }

    // ------------------------------------------------------------------
    // 3. 形状不封闭 ⇒ 不碰
    // ------------------------------------------------------------------

    @Test
    fun `形状不封闭——不误删`() {
        SaveDiagnostics.clear()
        val root = tempRoot()
        val dir = rt2(root)
        livePackage(dir)
        val member = memberNames().first()
        val survivors = listOf(
            "$member.tmp", // 没有 nano 段
            "$member..tmp", // nano 为空
            "$member.12a.tmp", // nano 非数字
            "$member.555.tmp.extra", // 后缀不封闭
            "eratw.foo.1.tmp", // 非 kojo- 成员
            "kojo-x.unknown.1.tmp", // 成员后缀不认识
        )
        for (name in survivors) age(File(dir, name).apply { writeText("x") })

        ModPackageInventory.gcOrphans(dir, mods(root))

        for (name in survivors) assertTrue("形状不封闭不许碰：$name", File(dir, name).isFile)
    }

    // ------------------------------------------------------------------
    // 4. 有未收口 journal ⇒ 先回放再判孤儿，包不被当半成品删
    // ------------------------------------------------------------------

    @Test
    fun `目录里有未收口journal时——先回放收口 完整包不被当半成品删`() {
        SaveDiagnostics.clear()
        val root = tempRoot()
        val dir = rt2(root)
        // 崩溃现场：容器与 manifest 已搬成 .bak、正式名缺失（正是「缺件」形状）。
        val moduleName = packageId + ModPackageInventory.MODULE_EXTENSION
        val manifestName = packageId + ModPackageInventory.MANIFEST_EXTENSION
        File(dir, "$moduleName.777.bak").writeText("OLD-MODULE")
        File(dir, "$manifestName.777.bak").writeText("OLD-MANIFEST")
        File(dir, packageId + ModPackageInventory.SOURCES_EXTENSION).writeText("src")
        val entries = listOf(
            ModArtifactJournal.Entry(moduleName, "$moduleName.777.bak", hadOld = true),
            ModArtifactJournal.Entry(manifestName, "$manifestName.777.bak", hadOld = true),
        )
        val journal = ModArtifactJournal.write(
            dir,
            ModArtifactJournal.Record(ModArtifactJournal.STATE_BEGIN, entries),
        )

        ModPackageInventory.gcOrphans(dir, mods(root))

        assertTrue("回放后容器必须回到正式名", File(dir, moduleName).isFile)
        assertTrue("回放后 manifest 必须回到正式名", File(dir, manifestName).isFile)
        assertFalse("journal 必须被回放收口", journal.exists())
        assertTrue("完整包不许被孤儿判据删掉", File(dir, packageId + ModPackageInventory.SOURCES_EXTENSION).isFile)
    }

    // ------------------------------------------------------------------
    // 5. 回归：资源面残留形状不受本次改动影响（两套形状不互相吞）
    // ------------------------------------------------------------------

    @Test
    fun `资源面残留形状照旧——不被事务残留判据抢走`() {
        SaveDiagnostics.clear()
        val root = tempRoot()
        val dir = rt2(root)
        val assetResidue = File(dir, "$packageId.assets.tmp-101").apply {
            mkdirs()
            File(this, "payload.bin").writeBytes(byteArrayOf(1))
            age(this)
        }

        ModPackageInventory.gcOrphans(dir, mods(root))

        assertFalse("资源面残留仍归资源面判据清理", assetResidue.exists())
        assertTrue(
            "留痕要说成资源面残留：${notesFor(assetResidue.name)}",
            notesFor(assetResidue.name).any { it.contains("资源面残留目录已删除") },
        )
    }
}
