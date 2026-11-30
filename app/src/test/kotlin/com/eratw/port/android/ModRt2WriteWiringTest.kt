package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 防遗漏结构闸（A-4）：`mods/rt2` 的每个写入口都必须在生产源里接进进程级写闸。
 *
 * 为什么要有这一条：三条入口的行为用例只能覆盖「入口是 pure JVM 可调」的那些（重编）；
 * SAF 导入与市场「装进游戏」的入口体是 `SettingsActivity` 的私有方法，JVM 单测够不到。
 * 于是用一条源扫描把「接线」本身钉住：
 *
 * 1. `Writer` 枚举的每个值在生产源里**恰有一个** `withWriter(Writer.X)` /
 *    `withWriterAsync(Writer.X)` 调用点 —— 新加第四入口只加枚举不接线，这里直接红；
 * 2. 每个构造 `ModImportController` 的生产文件都必须出现写闸调用 —— 新开一条绕过闸的
 *    导入链，这里也红；
 * 3. `SettingsActivity` 不许再把实例级旧闸 `modImportBusy` 请回来。
 *
 * 反向证明锚：把 `runModImport` 的 `withWriterAsync(Writer.SAF_IMPORT, …)` 摘回裸 `Thread`，
 * 第 1 条立刻红（枚举 3 个 / 调用点 2 个）；把 `marketBridgeImport` 的同款调用摘掉同理。
 */
class ModRt2WriteWiringTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 $name（试了 ${candidates.joinToString { it.path }}）")
    }

    private fun productionSources(): Map<String, String> {
        val dir = File("src/main/kotlin/com/eratw/port/android")
        assertTrue("测试工作目录里找不到 app 源根：${dir.absolutePath}", dir.isDirectory)
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.name to it.readText() }
    }

    /** 取一个函数体的文本（从签名到下一个同级 `private`/`internal`/`public` 函数之前）。 */
    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("源码里找不到函数：$signature", start >= 0)
        val rest = source.indexOf("\n    private fun ", start + signature.length)
        val rest2 = source.indexOf("\n    internal fun ", start + signature.length)
        val ends = listOfNotNull(
            if (rest >= 0) rest else null,
            if (rest2 >= 0) rest2 else null,
        )
        val end = ends.minOrNull() ?: source.length
        return source.substring(start, end)
    }

    @Test
    fun `三个写入口各自恰好一个闸调用点`() {
        val sources = productionSources()
        val callPoints = Regex("""withWriter(?:Async)?\(\s*ModRt2WriteGate\.Writer\.([A-Z_]+)""")
        val wired = sources.values
            .flatMap { text -> callPoints.findAll(text).map { it.groupValues[1] }.toList() }
        assertEquals(
            "Writer 枚举与生产接线点必须一一对应（少一个 = 有入口没接闸；多一个 = 枚举漏登记）",
            ModRt2WriteGate.Writer.values().map { it.name }.sorted(),
            wired.sorted(),
        )
    }

    @Test
    fun `构造导入控制器的生产文件都必须接写闸`() {
        val builders = productionSources()
            .filterValues { it.contains("= ModImportController(") }
        assertTrue("至少要有 SettingsActivity/ModRecompile 两处构造点，实为 ${builders.keys}", builders.size >= 2)
        builders.forEach { (name, text) ->
            assertTrue(
                "$name 构造了 ModImportController 却没有接写闸（withWriter/withWriterAsync）",
                text.contains(".withWriter(") || text.contains(".withWriterAsync("),
            )
        }
    }

    @Test
    fun `实例级旧闸不许回潮`() {
        val settings = sourceOf("SettingsActivity.kt")
        assertFalse(
            "modImportBusy 是 Activity 实例闸，导入线程跨实例存活时挡不住第二路；已由 RT2_WRITE_GATE 取代",
            settings.contains("modImportBusy"),
        )
    }

    @Test
    fun `装进游戏成功的分支必须置重开标记`() {
        val settings = sourceOf("SettingsActivity.kt")
        val bridgeWork = bodyOf(settings, "private fun marketBridgeImportWork(")
        assertTrue("桥成功分支必须判 Ok", bridgeWork.contains("MarketBridgeOutcome.Ok"))
        assertTrue("桥成功必须置重开标记（与 SAF 导入同一侧面出口）", bridgeWork.contains("setModRestartPending"))
        val chainFinished = bodyOf(settings, "private fun marketInstallOkFinished(")
        assertTrue("一键更新链成功必须置重开标记", chainFinished.contains("setModRestartPending"))
    }

    @Test
    fun `装进游戏被写闸拒绝时必须上屏一句`() {
        val settings = sourceOf("SettingsActivity.kt")
        val entry = bodyOf(settings, "private fun marketBridgeImport(")
        assertTrue(
            "忙拒必须给玩家可辨结果（bridgeRejectedRt2Busy → 状态行），不能只留日志",
            entry.contains("bridgeRejectedRt2Busy("),
        )
        assertTrue("忙拒仍要留日志归属（闸的 owner）", entry.contains("写闸被"))
    }
}
