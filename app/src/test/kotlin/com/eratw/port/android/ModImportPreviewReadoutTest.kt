package com.eratw.port.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7 / B6 预览数据层（纯 JVM）：
 *
 * - B7：逐包摘要带选中文件的原始字节数（zip = 整包字节、非 zip = 文件字节），
 *   供渲染出「所选文件名 + 体积」；
 * - B6：有源混装包里的 `.erbm` 被 ModZip.unpack（ModZip.kt:158-161 只收 .erb/.erh/chara）
 *   静默过滤，既不编译也不落盘 ⇒ [CodeFace.ignoredCompiledModules] > 0；纯源包 / 纯资源包恒 0。
 *
 * 文案落地在 a1 合流后移交的 ModImportCopy.kt；这里只钉数据判据。
 */
class ModImportPreviewReadoutTest {

    /** B7：逐包体积 = 选中文件的原始字节，zip 与直选文件都对。 */
    @Test
    fun `B7——逐包摘要带选中文件字节数且zip与非zip都对`() {
        val tmp = Files.createTempDirectory("eratw-readout").toFile()
        val zip = ReadoutFixture.zipOf("A.ERB" to "RETURN 0\n".toByteArray())
        val plain = "RETURN 1\n".toByteArray()
        val ready = ReadoutFixture.readyOf(
            ModImportPreview.compute(
                listOf(PickedModFile("包.zip", zip), PickedModFile("直选.ERB", plain)),
                File(tmp, "mods/rt2"),
            ),
        )
        assertEquals(2, ready.packages.size)
        assertEquals("zip 体积 = 整包字节", zip.size.toLong(), ready.packages[0].fileBytes)
        assertEquals("非 zip 体积 = 文件字节", plain.size.toLong(), ready.packages[1].fileBytes)
        tmp.deleteRecursively()
    }

    /** B6：有源 + .erbm 的混装包，.erbm 被静默过滤 ⇒ ignoredCompiledModules > 0。 */
    @Test
    fun `B6——混装包erbm被静默过滤时ignoredCompiledModules大于零`() {
        val tmp = Files.createTempDirectory("eratw-readout").toFile()
        val mixed = ReadoutFixture.zipOf(
            "A.ERB" to "RETURN 0\n".toByteArray(),
            "pkg/mod.erbm" to ByteArray(64) { 1 },
        )
        val ready = ReadoutFixture.readyOf(
            ModImportPreview.compute(listOf(PickedModFile("混装.zip", mixed)), File(tmp, "mods/rt2")),
        )
        assertTrue(
            "混装包的 .erbm 被 ModZip.unpack 静默过滤，必须计为 ignoredCompiledModules",
            ready.code.ignoredCompiledModules > 0,
        )
        assertEquals(1, ready.code.ignoredCompiledModules)
        // 既有字段语义不变（反向证明：不是把旧计数挪走）。
        assertEquals(1, ready.code.compiledModuleCount)
        assertEquals(1, ready.code.sourceFileCount)
        tmp.deleteRecursively()
    }

    /** B6 反向：纯源包没有 .erbm ⇒ ignoredCompiledModules == 0（不是恒真）。 */
    @Test
    fun `B6——纯源包ignoredCompiledModules为零`() {
        val tmp = Files.createTempDirectory("eratw-readout").toFile()
        val pure = ReadoutFixture.zipOf("A.ERB" to "RETURN 0\n".toByteArray())
        val ready = ReadoutFixture.readyOf(
            ModImportPreview.compute(listOf(PickedModFile("纯源.zip", pure)), File(tmp, "mods/rt2")),
        )
        assertEquals(0, ready.code.ignoredCompiledModules)
        assertEquals(1, ready.code.sourceFileCount)
        tmp.deleteRecursively()
    }
}

/** 读数夹具（内存 zip）。 */
private object ReadoutFixture {
    fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    fun readyOf(preview: Preview): Preview.Ready =
        preview as? Preview.Ready ?: throw AssertionError("预览应可用，实为 $preview")
}
