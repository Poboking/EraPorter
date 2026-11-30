package com.eratw.port.android

import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ModuleDescriptor
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 列表能力（排序 / 批量启停）的纯逻辑闸。
 *
 * 排序四个键各出升降序 + 空表 / 单元素 / 同键稳定性；批量选择钉 toggle / 全选 / prune /
 * changesTo 幂等。全 JVM，不碰 Compose，不碰 Activity。
 */
class ModListSorterTest {

    private fun mod(
        id: String,
        title: String = id,
        size: Long = 0L,
        at: Long = 0L,
        enabled: Boolean = true,
    ): InstalledMod = InstalledMod(
        packageId = id,
        displayName = title,
        version = "0.1",
        author = "",
        description = "",
        source = ModSource.DATA_PACKAGE,
        enabled = enabled,
        sizeBytes = size,
        importedAtMillis = at,
    )

    private fun ids(list: List<InstalledMod>) = list.map { it.packageId }

    @Test
    fun `空表与单元素排序原样返回`() {
        assertTrue(ModListSorter.sort(emptyList(), ModListSorter.SortKey.NAME).isEmpty())
        val one = listOf(mod("a"))
        assertEquals(one, ModListSorter.sort(one, ModListSorter.SortKey.SIZE, descending = true))
    }

    @Test
    fun `名称排序升降序 不区分大小写`() {
        val mods = listOf(mod("c", "Charlie"), mod("a", "apple"), mod("b", "Banana"))
        assertEquals(listOf("a", "b", "c"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.NAME)))
        assertEquals(listOf("c", "b", "a"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.NAME, true)))
    }

    @Test
    fun `体积与导入时间排序`() {
        val mods = listOf(
            mod("c", size = 30L, at = 100L),
            mod("a", size = 10L, at = 300L),
            mod("b", size = 20L, at = 200L),
        )
        assertEquals(listOf("a", "b", "c"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.SIZE)))
        assertEquals(listOf("c", "b", "a"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.SIZE, true)))
        assertEquals(listOf("c", "b", "a"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.IMPORTED_AT)))
        assertEquals(listOf("a", "b", "c"), ids(ModListSorter.sort(mods, ModListSorter.SortKey.IMPORTED_AT, true)))
    }

    @Test
    fun `启用态排序 停用沉底`() {
        val mods = listOf(mod("off", enabled = false), mod("on1"), mod("on2"))
        assertEquals(
            listOf("on1", "on2", "off"),
            ids(ModListSorter.sort(mods, ModListSorter.SortKey.ENABLED, descending = true)),
        )
    }

    @Test
    fun `同键稳定 回落到 packageId 且重复调用结果一致`() {
        val mods = listOf(mod("z", title = "same"), mod("a", title = "Same"), mod("m", title = "SAME"))
        val first = ids(ModListSorter.sort(mods, ModListSorter.SortKey.NAME))
        assertEquals(listOf("a", "m", "z"), first)
        val inputOrder = ids(mods)
        assertEquals("排序不改入参", inputOrder, ids(mods))
        assertEquals("重复排序稳定", first, ids(ModListSorter.sort(mods, ModListSorter.SortKey.NAME)))
    }

    @Test
    fun `体积排序键来自扫描落盘字节 成员与资源目录都计入`() {
        val root = Files.createTempDirectory("e1-size-sort").toFile()
        try {
            val rt2 = ModEnablement.rt2Dir(root).also { it.mkdirs() }
            fun writeManifest(id: String) {
                val descriptor = ModuleDescriptor(packageId = id, version = "0.1")
                File(rt2, "$id.manifest").writeBytes(ManifestCodec.encode(descriptor))
            }
            // 两个包名等长，manifest 字节数才相同；差额只来自大包多出的 .assets 成员。
            writeManifest("eratw.aaa")
            writeManifest("eratw.bbb")
            val assets = File(rt2, "eratw.bbb" + ModRt2Paths.ASSET_DIR_SUFFIX).also { it.mkdirs() }
            File(assets, "image.png").writeBytes(ByteArray(2048))

            val byId = ModManageScanner.scan(root).mods.associateBy { it.packageId }
            val small = byId.getValue("eratw.aaa").sizeBytes
            val big = byId.getValue("eratw.bbb").sizeBytes

            assertTrue("大包 sizeBytes 必须大于小包", big > small)
            assertEquals("差额恰为 .assets 目录成员的字节", 2048L, big - small)
            assertEquals(
                listOf("eratw.aaa", "eratw.bbb"),
                ids(ModListSorter.sort(byId.values.toList(), ModListSorter.SortKey.SIZE)),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `批量选择 toggle 全选 清空与陈旧 id 回收`() {
        val empty = ModBatchSelection.Empty
        assertTrue(empty.selected.isEmpty())
        val one = empty.toggle("a")
        assertTrue(one.isSelected("a"))
        assertTrue(one.toggle("a").selected.isEmpty())
        val all = one.selectAll(listOf("a", "b", "c"))
        assertEquals(setOf("a", "b", "c"), all.selected)
        assertEquals(setOf("a", "b"), all.pruneTo(listOf("a", "b", "gone")).selected)
        assertTrue(all.clear().selected.isEmpty())
    }

    @Test
    fun `批量启停只算真正要改的包且幂等`() {
        val mods = listOf(mod("a", enabled = true), mod("b", enabled = false), mod("c", enabled = false))
        val sel = ModBatchSelection.Empty.selectAll(listOf("a", "b", "c"))
        assertEquals(listOf("a"), sel.changesTo(mods, target = false))
        assertEquals(listOf("b", "c"), sel.changesTo(mods, target = true))
        assertTrue("已全部命中 target 时无变更", sel.changesTo(ModListSorter.sort(mods, ModListSorter.SortKey.NAME).map {
            if (it.enabled) it else it.copy(enabled = true)
        }, target = true).isEmpty())
        assertFalse(sel.isSelected("unselected"))
    }
}
