package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2 防遗漏结构闸：批量体验的三条接线都长在 `SettingsActivity` 的私有方法里，JVM 单测够不到
 * 它们的**行为**，于是照 [ModRt2WriteWiringTest] 的先例改用源扫描把「接线本身」钉住。
 *
 * 钉的五件事（缺一条这条闸就红）：
 * 1. 批次级进度：`runModImport` 必须把 `onBatchItem` 交给控制器（摘掉 ⇒ 进度永远不报）；
 * 2. 单项重试：宿主必须把 `onRetryBatchItem` 接进覆盖层动作组；
 * 3. 单项重试的落点必须走纯函数判定（[modImportBatchRetryOf]）而不是在 Activity 里另判一遍；
 * 4. 关页必须丢掉重试载荷（整包字节不许跟着结果页留在堆上）。
 * 5. 两条 B2 文案键必须真的接进 `ModImportChromeText`（键到了却还是 null，等于玩家面永远不亮）。
 *
 * 反向证明锚：摘掉 `onRetryBatchItem = ::retryBatchItem` 这一行，本类第 2 条立刻红。
 */
class ModImportBatchRetryWiringTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 $name（试了 ${candidates.map { it.path }}）")
    }

    @Test
    fun `批次级进度在宿主与控制器上都有接线`() {
        val activity = sourceOf("SettingsActivity.kt")
        assertTrue(
            "runModImport 必须把批次进度出口交给控制器",
            activity.contains("onBatchItem = ::postBatchItemStarted"),
        )
        assertTrue(
            "批次进度必须有回 UI 线程的投递点",
            activity.contains("private fun postBatchItemStarted(index: Int, total: Int)"),
        )
        assertTrue(
            "控制器必须把批次进度接到 runner 的每项开跑回调上",
            sourceOf("ModImportController.kt").contains("onItemStarted = onBatchItem"),
        )
    }

    @Test
    fun `单项重试在宿主上有完整接线`() {
        val activity = sourceOf("SettingsActivity.kt")
        assertTrue(
            "覆盖层动作组必须接上单项重试",
            activity.contains("onRetryBatchItem = ::retryBatchItem"),
        )
        assertTrue(
            "单项重试必须有宿主落点",
            activity.contains("private fun retryBatchItem(index: Int)"),
        )
        assertTrue(
            "重试的放行判定必须走纯函数（不许在 Activity 里另判一遍）",
            activity.contains("modImportBatchRetryOf(outcome, index)"),
        )
        assertTrue(
            "重试必须复用既有单包导入链（不是第二份导入实现）",
            activity.contains("runModImport(picked, emptyList(), ModImportCopy.of(language))"),
        )
    }

    @Test
    fun `结果块只按纯函数判定出重试钮`() {
        assertTrue(
            "覆盖层必须把重试动作传进批量结果块",
            sourceOf("ModImportUi.kt").contains("onRetryItem = actions.onRetryBatchItem"),
        )
        assertTrue(
            "结果块必须按 modImportBatchRetryOf 的判定决定出不出钮",
            sourceOf("ModImportBatchResultUi.kt").contains("modImportBatchRetryOf(outcome, line.itemIndex)"),
        )
    }

    @Test
    fun `关掉覆盖层会丢掉重试载荷`() {
        assertTrue(
            "dismissModImport 必须清掉批量结果里的重试入参字节",
            sourceOf("SettingsActivity.kt").contains("modImportState.withoutRetryPayloads()"),
        )
    }

    @Test
    fun `两条文案键在宿主接上了 键到即亮`() {
        val activity = sourceOf("SettingsActivity.kt")
        // 键的定义在 mod-host 的文案表里（app 只是消费方），先确认键本身在。
        val copySource = java.io.File(
            "../mod-host/src/main/kotlin/com/eratw/port/android/ModImportCopy.kt",
        ).readText()
        assertTrue(
            "批次进度句必须有键（否则进度行只能不渲染）",
            copySource.contains("val batchProgressFormat: String"),
        )
        assertTrue(
            "单项重试钮必须有键（否则失败项永远没有重试钮）",
            copySource.contains("val batchRetryLabel: String"),
        )
        // 接线：键在、宿主也必须传下去。摘掉任一处这两行就红。
        assertTrue(
            "宿主必须把批次进度句填词后交给覆盖层",
            activity.contains("batchProgressText = { index, total ->") &&
                activity.contains("copy.fill(copy.batchProgressFormat, index, total)"),
        )
        assertTrue(
            "宿主必须把重试钮文案交给覆盖层",
            activity.contains("batchRetryLabel = ModImportCopy.of(lang).batchRetryLabel"),
        )
    }
}
