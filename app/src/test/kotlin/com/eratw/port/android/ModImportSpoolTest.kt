package com.eratw.port.android

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3 的落盘暂存判据（`ModImportSpool`）——把「峰值下降」落成能跑的读数，而不是一句「降了」：
 *
 * 1. **流式写入逐字节保真**：落盘内容与源字节完全相等（大小 + 内容都比）；
 * 2. **超限行为与内存读一致**：超 `maxBytes` 收手、**不留半截文件**、返回 null——
 *    与 `UriNames.readBoundedBytes` 的「先累加、后判上限、不返回部分数据」同序；
 * 3. **每批一个目录**：新选择先清旧批（旧字节不该被当成本批输入，也不该继续占盘）；
 * 4. 暂存目录可整目录清空（关页 / 弃用）。
 */
class ModImportSpoolTest {

    private fun tempDir(): File = Files.createTempDirectory("eratw-d3-spool").toFile()

    @Test
    fun `流式落盘逐字节保真`() {
        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        val target = File(dir, "src-0.bin")
        val written = ModImportSpool.copyBounded(ByteArrayInputStream(payload), 1_000_000L, target)
        assertEquals("返回值 = 实写字节数", payload.size.toLong(), written)
        assertArrayEquals("落盘内容必须与源逐字节相同", payload, target.readBytes())
    }

    @Test
    fun `超限收手且不留半截文件`() {
        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        val target = File(dir, "src-big.bin")
        val oversized = ByteArray(4096)
        val written = ModImportSpool.copyBounded(ByteArrayInputStream(oversized), 1024L, target)
        assertNull("超限必须返回 null（与 readBoundedBytes 同一失败口径）", written)
        assertFalse("不许留下半截文件", target.exists())
    }

    @Test
    fun `新选择清掉上一批暂存`() {
        val cache = tempDir()
        val first = ModImportSpool.newSelection(cache)
        File(first, "src-0.bin").writeBytes(ByteArray(16))
        assertTrue(File(first, "src-0.bin").isFile)

        val second = ModImportSpool.newSelection(cache)
        assertEquals("新批必须是同一个暂存目录", first.absolutePath, second.absolutePath)
        assertFalse("上一批的文件必须清掉（旧字节不许被当成本批输入）", File(first, "src-0.bin").exists())
    }

    @Test
    fun `暂存可整目录清空`() {
        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        File(dir, "src-0.bin").writeBytes(ByteArray(16))
        File(dir, "nested").mkdirs()
        File(File(dir, "nested"), "x.bin").writeBytes(ByteArray(4))

        ModImportSpool.clear(cache)
        assertFalse("暂存树必须整棵删掉", ModImportSpool.dirOf(cache).exists())
    }
}
