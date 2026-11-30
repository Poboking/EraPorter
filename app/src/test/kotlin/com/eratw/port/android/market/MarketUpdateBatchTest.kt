package com.eratw.port.android.market

import com.eratw.port.android.market.MarketIndexEntry
import com.eratw.port.android.market.MarketViewModel.MarketGroup
import com.eratw.port.android.market.MarketViewModel.MarketRow
import com.eratw.port.android.market.MarketViewModel.MarketRowAction
import com.eratw.port.android.market.UpdateCheckState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3「全部更新」纯模型（[MarketUpdateBatch]）的定向用例。
 *
 * 三条判据，逐条都有反向证明锚：
 * 1. **三态计数**：有更新 / 已最新 / 检查失败各数各的，`Ahead` 单列，`null`（没装）不进计数；
 *    → 把 `Ahead` 折进 `latest` 即红（「本地更超前」被说成「已最新」）。
 * 2. **单项失败不中断整批**：5 项里第 2 项失败、第 5 项抛异常 ⇒ 其余 3 项照跑、汇报
 *    `attempted = done + failures`；→ 改成失败即 `break` 即红。
 * 3. **失败项可定位**：失败项带 键 / 名称 / 版本 / 原因；→ 只留原因不带名称即红。
 */
class MarketUpdateBatchTest {

    private fun row(
        name: String,
        version: String = "1.0",
        action: MarketRowAction = MarketRowAction.UPDATE,
    ): MarketRow = MarketRow(
        entry = MarketIndexEntry(
            kind = "mod",
            id = name,
            version = version,
            name = name,
            author = "tester",
            license = "CC0",
            redistribute = true,
            minAppVersion = "0.1",
            summary = "",
            sourceUrl = "",
            gameId = null,
            zipUrl = "https://example.invalid/$name.zip",
            zipSha256 = "0".repeat(64),
            zipBytes = 1L,
            fileCount = 1,
            unpackedBytes = 1L,
            coverUrl = null,
        ),
        appOk = true,
        installed = false,
        update = UpdateCheckState.Updatable(version),
        action = action,
    )

    private fun group(vararg rows: MarketRow): MarketGroup =
        MarketGroup(kind = "mod", label = "Mod", rows = rows.toList())

    @Test
    fun `三态计数各数各的 没装不进计数`() {
        val tally = MarketUpdateBatch.tally(
            mapOf(
                "a" to UpdateCheckState.Updatable("2.0"),
                "b" to UpdateCheckState.Latest(sameContainer = true),
                "c" to UpdateCheckState.Latest(sameContainer = false),
                "d" to UpdateCheckState.Failed("版本号读不出"),
                "e" to UpdateCheckState.Ahead("9.9"),
                "f" to null,
            ),
        )
        assertEquals("有更新", 1, tally.updatable)
        assertEquals("已最新", 2, tally.latest)
        assertEquals("检查失败", 1, tally.failed)
        assertEquals("本机更新（Ahead 不许并进 latest）", 1, tally.ahead)
        assertEquals("三态总行数", 5, tally.checked)
        assertTrue(tally.hasUpdatable)
    }

    @Test
    fun `批量目标只取可更新行且保持名单顺序`() {
        val targets = MarketUpdateBatch.targets(
            listOf(
                group(row("b-mod"), row("a-mod", action = MarketRowAction.INSTALL)),
                group(row("c-mod")),
            ),
        )
        assertEquals(
            "只取 UPDATE 行、顺序照名单（不重排）",
            listOf("b-mod", "c-mod"),
            targets.map { it.name },
        )
        assertEquals("键形态 = kind/id@version", "mod/b-mod@1.0", targets.first().key)
    }

    @Test
    fun `单项失败不中断整批 且失败项可定位`() {
        val targets = (1..5).map { MarketUpdateTarget("mod/p$it@1.0", "p$it", "1.0") }
        val report = MarketUpdateBatch.run(targets) { target ->
            when (target.name) {
                "p2" -> "下载失败：连接超时"
                "p5" -> error("模拟未预期异常")
                else -> null
            }
        }
        assertEquals("尝试数 = 全部目标", 5, report.attempted)
        assertEquals("失败不中断：其余三项照跑", 3, report.done)
        assertEquals("失败项两条", 2, report.failures.size)
        assertEquals(
            "汇报必须自洽：done + failures == attempted（静默吞项在这里红）",
            report.attempted,
            report.done + report.failures.size,
        )
        val first = report.failures.first()
        assertEquals("定位键", "mod/p2@1.0", first.key)
        assertEquals("定位名称", "p2", first.name)
        assertEquals("定位版本", "1.0", first.version)
        assertTrue("定位原因", first.reason.contains("连接超时"))
        val thrown = report.failures.last()
        assertEquals("异常项也要可定位（不吞）", "p5", thrown.name)
        assertTrue("异常原因取消息或类名", thrown.reason.isNotBlank())
    }

    @Test
    fun `全成功时汇报无失败项`() {
        val targets = (1..3).map { MarketUpdateTarget("mod/ok$it@1.0", "ok$it", "1.0") }
        val report = MarketUpdateBatch.run(targets) { null }
        assertEquals(3, report.attempted)
        assertEquals(3, report.done)
        assertTrue(report.failures.isEmpty())
    }

    @Test
    fun `接线哨兵 抬头三态与全部更新按钮都取表 宿主接了动作`() {
        val ui = sourceOf("MarketUpdateBar.kt")
        assertTrue("抬头必须显示三态计数（updateTallyFormat）", ui.contains("copy.updateTallyFormat"))
        assertTrue("「全部更新」按钮文案取表（updateAllButtonFormat）", ui.contains("copy.updateAllButtonFormat"))
        assertTrue("汇报行取表（updateBatchDoneFormat）", ui.contains("copy.updateBatchDoneFormat"))
        assertTrue("失败项逐行定位（updateBatchFailedLineFormat）", ui.contains("copy.updateBatchFailedLineFormat"))
        assertTrue(
            "按钮只在有可更新项且空闲时亮（不演死按钮）",
            ui.contains("enabled = tally.hasUpdatable && state.installingKey == null && !state.busy"),
        )
        val host = sourceOf("SettingsActivity.kt")
        assertTrue("宿主必须接上 onUpdateAll", host.contains("onUpdateAll = ::marketUpdateAll"))
        assertTrue("宿主批量循环逐项装并收口汇报", host.contains("MarketUpdateReport(attempted = targets.size"))
        assertFalse(
            "批量不许在第一项失败就退出（for 循环里不得出现 break）",
            host.substringAfter("private fun marketUpdateAll()")
                .substringBefore("private fun marketInstall(")
                .contains("break"),
        )
    }

    private fun sourceOf(relative: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/market/$relative"),
            File("src/main/kotlin/com/eratw/port/android/$relative"),
            File("../app/src/main/kotlin/com/eratw/port/android/market/$relative"),
            File("../app/src/main/kotlin/com/eratw/port/android/$relative"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relative（试了 ${candidates.joinToString { it.path }}）")
        return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }
}
