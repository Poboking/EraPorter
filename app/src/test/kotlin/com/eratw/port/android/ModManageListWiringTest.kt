package com.eratw.port.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * E1 接线的出口判据（列表能力：排序 / 升降序指示 / 批量启停）。
 *
 * 1. **方向按钮显示当前方向**，不借用任何排序键标签——这是接线中途真实发生过的 UI 错
 *    （「降序切换按钮显示成了第一个排序标签」），[modSortDirectionLabel] 是它的判据；
 * 2. **切排序不丢勾选**：排序键与选择集在 [ModManageListUi] 里分列，换排序只换前者；
 * 3. **批量启停一次成批**：批量条只把 `changesTo(...)` 算出的 id 清单交给宿主的
 *    `onBatchToggle`，**不循环调单项 onToggle**（那会 N 次重扫）；宿主回调一次写完 marker、
 *    只排一次重扫；
 * 4. **装后缺依赖判据与装前同一实现**（`missingRequiresOf`），扫描器不再留第二份复刻。
 *
 * 前两条是纯函数判据；后两条是接线哨兵（源码级，防回退）。
 */
class ModManageListWiringTest {

    // ------------------------------------------------------------------
    // 1. 方向按钮：当前方向的独立标签
    // ------------------------------------------------------------------

    @Test
    fun `方向按钮按当前方向取标签，永不回落到排序键标签`() {
        val labels = ModManageListUi.DirectionLabels(ascending = "升序 ↑", descending = "降序 ↓")
        val sortNames = listOf("名称", "体积", "导入时间", "启用态")
        assertEquals("降序态必须显示降序标签", "降序 ↓", modSortDirectionLabel(labels, descending = true))
        assertEquals("升序态必须显示升序标签", "升序 ↑", modSortDirectionLabel(labels, descending = false))
        assertFalse(
            "方向按钮不得显示成某个排序键（接线中途的真实 UI 错）",
            modSortDirectionLabel(labels, descending = true) in sortNames,
        )
        assertNull("没接标签就不出方向按钮", modSortDirectionLabel(null, descending = true))
    }

    // ------------------------------------------------------------------
    // 2. 切排序不丢勾选
    // ------------------------------------------------------------------

    @Test
    fun `切换排序键与方向时选择集原样保留`() {
        val selection = ModBatchSelection(setOf("kojo-a", "kojo-b"))
        val before = ModManageListUi(
            sortKey = ModListSorter.SortKey.NAME,
            descending = false,
            selection = selection,
        )
        // 宿主切排序只改这两个字段（onSortChange 回调的形状），选择集不在其中。
        val after = before.copy(sortKey = ModListSorter.SortKey.SIZE, descending = true)
        assertEquals("切排序不得丢勾选", selection, after.selection)
        assertEquals(2, after.selection.selected.size)
        assertTrue(after.selection.isSelected("kojo-a") && after.selection.isSelected("kojo-b"))
    }

    // ------------------------------------------------------------------
    // 3. 批量启停一次成批（接线哨兵）
    // ------------------------------------------------------------------

    @Test
    fun `批量条只交 changesTo 清单给 onBatchToggle，不循环调单项 onToggle`() {
        val ui = sourceOf("ModManageUi.kt")
        val bar = ui.substringAfter("internal fun ModManageListBar(").substringBefore("\n}\n")
        assertTrue("批量按钮必须交 changesTo 算出的清单：$bar", bar.contains("changesTo(visibleMods, target = true)"))
        assertTrue("停用方向同一条成批路径", bar.contains("changesTo(visibleMods, target = false)"))
        assertTrue("必须走 onBatchToggle", bar.contains("onBatchToggle("))
        assertFalse(
            "批量条里不许出现单项 onToggle（那会 N 次重扫 / N 条提示）",
            Regex("""actions\.onToggle\b""").containsMatchIn(bar),
        )
        assertFalse("不许用 !! 断言宿主必已接线（未接线时应整条不渲染）", bar.contains("onBatchToggle!!"))
    }

    @Test
    fun `宿主批量回调一次写完 marker 且只排一次重扫`() {
        val activity = sourceOf("SettingsActivity.kt")
        val body = activity.substringAfter("val onBatchToggleMod").substringBefore("// RT2 玩家排序配置")
        assertTrue("批量回调应存在并接到卡上", activity.contains("onBatchToggle = onBatchToggleMod"))
        assertEquals(
            "重扫请求在批量路径里只能出现一次（一次成批的判据）",
            1,
            Regex("""modScanRequest \+= 1""").findAll(body).count(),
        )
        assertTrue("批量路径写 marker 走 setEnabled", body.contains("ModEnablement.setEnabled("))
        assertTrue("成功批量同样要置重开标记", body.contains("UiPrefs.setModRestartPending(context)"))
        assertFalse("批量路径不得反向调用单项 onToggleMod", body.contains("onToggleMod("))
    }

    // ------------------------------------------------------------------
    // 4. 装后缺依赖判据与装前同一实现
    // ------------------------------------------------------------------

    @Test
    fun `扫描器的缺依赖判据挂着 C2 合流替身标记（共用实现落地后替换）`() {
        val model = sourceOf("ModManageModel.kt")
        // 本分支没有 C2 的 missingRequiresOf（未合流），所以这里钉的是「债务可见」：
        // 私有判据必须带 TODO(c2-merge) 标记，合流后按标记换成共用实现，不留两份。
        assertTrue("私有判据必须带 C2 合流标记", model.contains("TODO(c2-merge)"))
        assertTrue(
            "私有判据本身的键解析必须走同一语法权威",
            model.contains("ModuleDescriptor.parseRequiresConstraint(entry)"),
        )
    }

    // ------------------------------------------------------------------
    // 夹具：源码级哨兵（与 ModImportBatchWireTest 同口径）
    // ------------------------------------------------------------------

    private fun sourceOf(name: String): String =
        File("src/main/kotlin/com/eratw/port/android/$name").readText()
            // 仓库工作树是 CRLF；切片谓词按 \n 写，先归一（否则 substringBefore 命不中、切片跑到文件尾）。
            .replace("\r\n", "\n")
}
