package com.eratw.port.android.hybrid

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 混合层「行口径与快照取文」的**源码面**回归闸（HYBRID-REFACTOR-1 阶段 2）。
 *
 * 为什么是源码面：[HybridRenderController] 由帧泵驱动，帧间滚动会让两次 snapshotText 看到
 * 前后两屏（P1-3），而命中闸的行号换算一旦被调用方与闸各做一次就是整片错位（P0-2）。
 * 这两条都是「少写一行 / 多写一行」的结构性约束，纯数据面用例只能覆盖当次实现，改回去
 * 未必变红；这里直接把调用形状钉住。
 */
class HybridSnapshotDisciplineTest {

    private val src: String by lazy {
        val root = File("").absoluteFile
        val candidates = listOf(
            File(root, "src/main/kotlin/com/eratw/port/android/hybrid/HybridRenderController.kt"),
            File(root, "app/src/main/kotlin/com/eratw/port/android/hybrid/HybridRenderController.kt"),
        )
        val path = candidates.firstOrNull { it.isFile }
            ?: error("找不到 HybridRenderController.kt，工作目录 = " + root)
        path.readText()
    }

    /** 一帧只取一次正文：取指纹与提取器共享同一份 texts。 */
    @Test
    fun dirtyFrameTakesTheScreenSnapshotExactlyOnce() {
        val reads = Regex("""screen\.snapshotText\(\)""").findAll(src).count()
        assertEquals("本帧只许调一次 snapshotText（P1-3）", 1, reads)
        assertTrue(
            "提取器必须吃同一份 texts（extractWithStats 的显式 texts 形态）",
            src.contains("FragmentExtractor.extractWithStats(screen, screenKey, texts)"),
        )
    }

    /** 命中行只折一次：闸吃快照行，控制器不得再减可见行基址。 */
    @Test
    fun hitGateReceivesSnapshotRowsWithoutASecondRebase() {
        assertTrue("命中闸必须直收快照行", src.contains("active.resolve(snapshotRow, col)"))
        assertTrue(
            "控制器不得把快照行先折成视口行（FragmentHitGate.resolve 内部只减一次）",
            !src.contains("snapshotRow - frameRowBase"),
        )
    }
}
