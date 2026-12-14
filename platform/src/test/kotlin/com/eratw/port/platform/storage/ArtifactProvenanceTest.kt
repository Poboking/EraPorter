package com.eratw.port.platform.storage

import java.io.File
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ArtifactProvenance]：产物「代」核对与整对自愈。
 *
 * 真机判例（2026-12-15，eratk）复现的就是这里的第二个用例：同一个 `versionCode` 下盘上留着
 * **上一代侧车**（`program.erbc` 逐字节相同、`program.meta` 不同 ⇒ 缺九条技能私有 `#DIM`），
 * 解包器按版本号判「同版已在位」跳过，运行期报「未定义的变量 スキルID群」。
 */
class ArtifactProvenanceTest {

    private fun tempDir(name: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "artifact-provenance-$name-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    /** 造一份「产物」：侧车头部带 `program-sha256` 声明，正文字节可控（模拟异代）。 */
    private fun writeArtifacts(root: File, programBytes: ByteArray, metaBody: String) {
        val dir = File(root, ArtifactProvenance.ARTIFACT_DIR)
        dir.mkdirs()
        File(dir, "program.erbc").writeBytes(programBytes)
        val declared = sha256Hex(programBytes)
        val metaText = buildString {
            append("format-version 3\n")
            append("engine \"erbcc test\"\n")
            append("program-sha256 \"$declared\"\n")
            append("labels 3\n")
            append(metaBody)
            append('\n')
        }
        File(dir, "program.meta").writeText(metaText, Charsets.UTF_8)
        File(dir, "program.stmt.idx").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "manifest.txt").writeText("manifest\n", Charsets.UTF_8)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private class DirTree(private val root: File) : GameAssetTree {
        override fun openFile(path: String): InputStream? {
            val file = File(root, path)
            return if (file.isFile) file.inputStream() else null
        }

        override fun listDir(path: String): List<String> {
            val dir = File(root, path)
            return if (dir.isDirectory) dir.list().orEmpty().sorted() else emptyList()
        }

        override fun fileSize(path: String): Long? {
            val file = File(root, path)
            return if (file.isFile) file.length() else null
        }
    }

    @Test
    fun `头部声明解析按行取值，缺声明返回 null`() {
        val head = (
            "format-version 3\n" +
                "engine \"erbcc 0.1.0-SNAPSHOT\"\n" +
                "program-sha256 \"A9D3500949B8CAF38D4F3E36FDC01228490029AF34377BB1477AE2363F3447FA\"\n"
            ).toByteArray(Charsets.UTF_8)
        assertEquals(
            "声明值统一小写，便于与实测摘要直接比",
            "a9d3500949b8caf38d4f3e36fdc01228490029af34377bb1477ae2363f3447fa",
            ArtifactProvenance.declaredProgramSha256(head, head.size),
        )
        assertEquals(
            "没有声明行 → null（调用方不据此拦）",
            null,
            ArtifactProvenance.declaredProgramSha256("format-version 3\n".toByteArray(), 16),
        )
    }

    @Test
    fun `同版号但侧车不是这一代时判异代并可整对自愈`() {
        val assets = tempDir("assets")
        val gameRoot = tempDir("root")
        // program.erbc 两代逐字节相同（折叠面修复只动侧车），侧车正文不同。
        val program = ByteArray(64 * 1024) { (it % 251).toByte() }
        writeArtifacts(assets, program, metaBody = ";旧代：private-dims 40316")
        writeArtifacts(gameRoot, program, metaBody = ";旧代：private-dims 40316")

        val tree = DirTree(assets)
        val same = ArtifactProvenance.check(tree, gameRoot, bundledVersionCode = 9, bundleStamp = 1L)
        assertFalse("两代相同 ⇒ 不判异代（${same.describe()}）", same.foreign)

        // 随包升到新代（同一 versionCode，像并发出包那样只换了 APK 安装时间），盘上仍是旧代。
        writeArtifacts(assets, program, metaBody = ";新代：private-dims 40325")
        val stale = ArtifactProvenance.check(tree, gameRoot, bundledVersionCode = 9, bundleStamp = 2L)
        assertTrue("同一 versionCode 下侧车不同 ⇒ 必须判异代（${stale.describe()}）", stale.foreign)
        assertNotNull(stale.bundled)
        assertNotNull(stale.onDisk)
        assertTrue(stale.bundled!!.metaSha256 != stale.onDisk!!.metaSha256)

        val repaired = ArtifactProvenance.repair(tree, gameRoot)
        assertTrue("整对重装应成功：${repaired.describe()}", repaired.repaired)
        assertEquals("四个产物条目整对落盘", 4, repaired.copiedFiles)

        val after = ArtifactProvenance.check(tree, gameRoot, bundledVersionCode = 9, bundleStamp = 2L)
        assertFalse("自愈后复核必须同代（${after.describe()}）", after.foreign)
        assertTrue(
            "盘上侧车换成随包那一代",
            File(File(gameRoot, ArtifactProvenance.ARTIFACT_DIR), "program.meta")
                .readText(Charsets.UTF_8)
                .contains("private-dims 40325"),
        )
        assertFalse(
            "中间文件不许留在盘上",
            File(File(gameRoot, ArtifactProvenance.ARTIFACT_DIR), "program.meta.repair").exists(),
        )
    }

    @Test
    fun `随包缺件时不碰盘`() {
        val assets = tempDir("assets-missing")
        val gameRoot = tempDir("root-missing")
        val program = ByteArray(1024) { 7 }
        writeArtifacts(assets, program, metaBody = ";新代")
        writeArtifacts(gameRoot, program, metaBody = ";旧代")
        File(File(assets, ArtifactProvenance.ARTIFACT_DIR), "program.stmt.idx").delete()

        val before = File(File(gameRoot, ArtifactProvenance.ARTIFACT_DIR), "program.meta").readText(Charsets.UTF_8)
        val result = ArtifactProvenance.repair(DirTree(assets), gameRoot)
        assertFalse("随包缺件 ⇒ 不装（${result.describe()}）", result.repaired)
        assertEquals(
            "盘上一个字节都不许动",
            before,
            File(File(gameRoot, ArtifactProvenance.ARTIFACT_DIR), "program.meta").readText(Charsets.UTF_8),
        )
    }

    @Test
    fun `盘上刻意比随包新时不插手`() {
        assertTrue("同版要核（并发出包的同版号判例）", ArtifactProvenance.needsCheck(9, 9))
        assertTrue("盘上更旧要核", ArtifactProvenance.needsCheck(8, 9))
        assertFalse("盘上来自更高版本数据包 ⇒ 让位，不拿随包打回旧版", ArtifactProvenance.needsCheck(10, 9))
        assertTrue("没有标记（首启）也要核", ArtifactProvenance.needsCheck(-1, 9))
    }
}