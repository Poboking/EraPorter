package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5 收尾的**接线结构哨兵**（源码级，纯 JVM）。
 *
 * 为什么用源码哨兵而不是行为用例：这三处都在 7000 行的 `SettingsActivity` 里，且需要
 * Activity 生命周期 / Compose 才能真跑（本机无 Robolectric 设备面）。行为语义已由
 * [ModFailureRecordingTest]（映射）与 [ModFailureRecorderTest]（旁路）覆盖，这里只钉
 * 「接线没有被后来的重构摘掉」——摘掉即红。
 */
class ModFailureWiringTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $name（${candidates.joinToString { it.path }}）")
        return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `SAF收口与市场桥半边都写了台账`() {
        val src = sourceOf("SettingsActivity.kt")
        assertTrue(
            "导入线程收口必须调 recordFailureEvent（SAF 侧写台账）",
            src.contains("recordFailureEvent(event, startedAt, singleName)") &&
                src.contains("recordFailureEvent(failed, startedAt, singleName)"),
        )
        assertTrue(
            "市场桥失败半边必须调 recordMarket（同一张台账，kind=MARKET_BRIDGE）",
            src.contains("recorder.recordMarket(") &&
                src.contains("ModFailureRecording.MARKET_BRIDGE"),
        )
        assertTrue(
            "空装配时不得落地：SAF 侧必须 failureRecorder ?: return，市场侧必须 ?.let 包住",
            src.contains("val recorder = failureRecorder ?: return") &&
                src.contains("failureRecorder?.let { recorder ->"),
        )
    }

    @Test
    fun `导入卡渲染回看行且冷启读一次`() {
        val src = sourceOf("SettingsActivity.kt")
        assertTrue("导入卡必须出回看块", src.contains("ModFailureHistoryLines(copy)"))
        assertTrue(
            "回看行必须用文案键（禁内联字面量）",
            src.contains("copy.failureHistoryTitle") &&
                src.contains("copy.failureHistoryEmpty") &&
                src.contains("copy.failureHistoryLineFormat"),
        )
        assertTrue(
            "冷启必须读一次历史并发布",
            src.contains("ModFailureHistoryShelf.publish(history)"),
        )
        assertTrue(
            "失败写完后必须刷新回看（当场可见）",
            src.contains("refreshFailureHistory(recorder)"),
        )
        assertTrue(
            "阶段名必须取自 lastProgressStage（不是硬编码）",
            src.contains("lastProgressStage?.name ?: \"UNKNOWN\""),
        )
    }
}
