package com.eratw.port.render.canvas

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 覆盖层吞点与度量快照缓存的**源码面**回归闸（HYBRID-REFACTOR-1 实施组 A 的 P0-1 / P1-3）。
 *
 * ## 为什么是源码面
 *
 * 与 [CanvasTapOutcomeAuditTest] 同口径：[CanvasConsoleView] 是 Android `View`，本模块只有
 * 纯 JVM 单测，实例化要真 `ConsoleScreen` / `Viewport` / 布局测量。这里只钉可判的结构与顺序：
 *
 * 1. 吞点走 [fragmentHitInterceptor] 的同一条判据，且**先于**原版命中链返回；
 * 2. 只读查询 [CanvasConsoleView.isOverlaySwallowingAt] 无副作用（不改指针、不排重绘）；
 * 3. 长按取提示在覆盖层吞点区让位；
 * 4. 度量快照按版面键缓存：命中路径在 [rowLayout] 之前 return，且缓存字段不持有活动屏。
 */
class CanvasOverlayAndMetricsCacheAuditTest {

    private val src: String by lazy {
        Path.of("").toAbsolutePath()
            .resolve("src/main/kotlin/com/eratw/port/render/canvas/CanvasConsoleView.kt")
            .readText()
    }

    /** 取某个 `fun xxx(` 的函数体（按大括号配平；与 CanvasTapOutcomeAuditTest 同一把尺）。 */
    private fun bodyOf(signature: String): String {
        val start = src.indexOf(signature)
        assertTrue(start >= 0, "源码里找不到 $signature")
        val open = src.indexOf('{', start)
        assertTrue(open >= 0, "$signature 后没有函数体")
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return stripComments(src.substring(open + 1, i))
                }
                else -> {}
            }
            i++
        }
        error("$signature 的函数体没有配平")
    }

    private fun stripComments(body: String): String = body.lineSequence().joinToString("\n") { line ->
        val i = line.indexOf("//")
        if (i >= 0) line.substring(0, i) else line
    }

    private val tapBody: String by lazy { bodyOf("fun tap(") }

    /** 吞点分支：命中覆盖层时回 `swallowedByOverlay = true`，且不进入原版命中/提交链。 */
    @Test
    fun `覆盖层吞点回传 swallowedByOverlay 并短路`() {
        assertTrue(
            Regex("""val swallowedByOverlay: Boolean = false""").containsMatchIn(src),
            "TapOutcome 必须有缺省 false 的新状态位：老调用方零行为变化",
        )
        assertTrue(
            tapBody.contains("if (isOverlaySwallowingAt(x, y))"),
            "tap 的覆盖层分支必须复用 isOverlaySwallowingAt 这同一判据（不许各写一份）",
        )
        assertTrue(
            tapBody.contains("TapOutcome(hit = null, snappedToBottom = false, swallowedByOverlay = true)"),
            "吞掉时三字段要一起给：命中 null、不贴底、由覆盖层吃掉",
        )
        val swallow = tapBody.indexOf("isOverlaySwallowingAt(")
        val hit = tapBody.indexOf("hitOnCurrentView(")
        val snap = tapBody.indexOf("snapToBottomForTap(")
        assertTrue(swallow >= 0 && hit >= 0 && snap >= 0, "tap 里缺吞点/命中/贴底中的一段")
        assertTrue(swallow < hit, "覆盖层必须先于原版命中判断（否则会被 ButtonLayer 抢走）")
        assertTrue(swallow < snap, "覆盖层吞点必须连贴底一起跳过")
    }

    /** 只读查询：签名公开、纯查询，不改指针状态也不排重绘。 */
    @Test
    fun `isOverlaySwallowingAt 是公开纯查询`() {
        assertTrue(
            Regex("""fun isOverlaySwallowingAt\(x: Float, y: Float\): Boolean""").containsMatchIn(src),
            "覆盖层判据必须是公开只读方法，供长按/双击等入口复用",
        )
        val body = bodyOf("fun isOverlaySwallowingAt(")
        assertTrue(body.contains("fragmentHitInterceptor ?: return false"), "没有拦截器时恒 false，关态零开销")
        assertTrue(body.contains("val cell = gridMetricsSnapshot().pxToGridCell(x, y)"), "像素点按度量快照反算格坐标")
        assertTrue(
            body.contains("return cell != null && interceptor(cell.first, cell.second)"),
            "点不在格内恒 false；在格内就问覆盖层（与 tap 同一判据）",
        )
        assertFalse(body.contains("clearPointer("), "纯查询不许改指针状态")
        assertFalse(body.contains("invalidate()"), "纯查询不许排重绘")
        assertFalse(body.contains("requestRedraw()"), "纯查询不许排重绘")
    }

    /** 长按取提示：覆盖层吞点区没有原版提示，必须让位返回 null。 */
    @Test
    fun `tooltipAt 在覆盖层吞点区返回 null`() {
        val body = bodyOf("fun tooltipAt(")
        val gate = body.indexOf("isOverlaySwallowingAt(x, y)")
        val div = body.indexOf("divTooltipAt(")
        assertTrue(gate >= 0, "tooltipAt 必须问覆盖层判据")
        assertTrue(gate < div, "吞点判定要放在所有提示来源之前")
        assertTrue(
            Regex("""if \(isOverlaySwallowingAt\(x, y\)\) return null""").containsMatchIn(body),
            "覆盖层吞点区直接 return null",
        )
    }

    /** 度量快照缓存：命中路径在 [rowLayout] 之前 return，失效动作集中在一个私有方法。 */
    @Test
    fun `度量快照按版面键缓存且命中路径不排字`() {
        val body = bodyOf("fun gridMetricsSnapshot(")
        assertTrue(
            body.contains("if (cached != null && gridMetricsKey?.contentEquals(scratch) == true) return cached"),
            "命中路径必须零分配比较（contentEquals）并直接交回上次的快照",
        )
        val guard = body.indexOf("return cached")
        val layout = body.indexOf("rowLayout(")
        assertTrue(guard >= 0 && layout >= 0 && guard < layout, "缓存命中时不许走到 rowLayout（静止帧零 list.render）")
        assertTrue(body.contains("gridMetricsCache = metrics"), "未命中才算完并回填缓存")
        assertTrue(body.contains("gridMetricsKey = scratch.copyOf()"), "键要留一份，暂存数组会被下一帧覆写")

        val invalidate = bodyOf("private fun invalidateGridMetrics(")
        assertTrue(invalidate.contains("gridMetricsCache = null"), "作废要丢快照")
        assertTrue(invalidate.contains("gridMetricsKey = null"), "作废要丢键")
        assertTrue(invalidate.contains("gridMetricsEpoch += 1"), "同屏原地重写要靠代数区分")
    }

    /** 缓存不能钉住活动屏：字段只存快照与键，屏身份只以 identityHashCode 入键。 */
    @Test
    fun `度量缓存字段不持有活动屏`() {
        val fieldBlock = src.substring(
            src.indexOf("private var gridMetricsCache"),
            src.indexOf("private var gridMetricsEpoch"),
        )
        assertFalse(fieldBlock.contains("ConsoleScreen"), "缓存字段不许持有 ConsoleScreen（会话释放会泄漏）")
        assertFalse(fieldBlock.contains("ConsoleFeed"), "缓存字段不许持有 ConsoleFeed")
        val keyBody = bodyOf("private fun fillGridMetricsKey(")
        assertTrue(keyBody.contains("System.identityHashCode(console)"), "屏身份只以 identityHashCode 入键")
        assertTrue(keyBody.contains("console?.list?.rowCount"), "行数进键")
        assertTrue(keyBody.contains("console?.visibleRowBase"), "可见行基址进键")
        assertTrue(keyBody.contains("console?.viewport?.heightLines"), "视口行数进键")
    }

    /** 失效接线：内容推进、换屏/摘屏、释放保留面、离窗都记账。 */
    @Test
    fun `度量缓存失效接线覆盖各条换代路径`() {
        val wiring = src.split("invalidateGridMetrics()").size - 1
        assertTrue(
            wiring >= 9,
            "期望至少 9 处接线（多处一并生效不算错，少一处就是漏作废）：实际 $wiring",
        )
        assertTrue(
            bodyOf("fun submitSnapshot(").contains("invalidateGridMetrics()"),
            "同屏同行数的原地重写看不出来，submitSnapshot 必须显式作废",
        )
        assertTrue(
            bodyOf("fun attachFeed(").contains("invalidateGridMetrics()"),
            "换装配体必须作废",
        )
        assertTrue(
            bodyOf("override fun onDraw(").contains("if (attached.pump().isNotEmpty())"),
            "feed 有脏区才作废（静止帧零开销）",
        )
        assertTrue(
            bodyOf("fun releaseSession(").contains("invalidateGridMetrics()"),
            "会话释放必须清缓存",
        )
        assertTrue(
            bodyOf("fun releaseMemoryCaches(").contains("invalidateGridMetrics()"),
            "深收口必须清缓存",
        )
        assertTrue(
            bodyOf("override fun onDetachedFromWindow(").contains("invalidateGridMetrics()"),
            "离窗必须清缓存",
        )
    }
}
