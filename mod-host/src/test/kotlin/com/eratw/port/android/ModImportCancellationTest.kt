package com.eratw.port.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * B1 协作式取消令牌的语义（纯 JVM，不依赖 Android）。
 *
 * 断言口径：
 * - 未请求 ⇒ 相位边界不抛，导入照常推进；
 * - 请求后 ⇒ 每个相位边界的 [ModImportCancellation.throwIfRequested] 立刻抛
 *   [ModImportCancelledException]（这是「取消后盘上零残留」的执行前提：边界不动盘）；
 * - 请求幂等（诊断只记一次）、跨线程可见（UI 线程 request → 导入线程下一次边界就停）、
 *   两个令牌互不影响（不是全局单例，避免一次导入的取消误伤另一条链）。
 */
class ModImportCancellationTest {

    @Test
    fun `未请求时相位边界不抛`() {
        val token = ModImportCancellation()
        assertFalse(token.isRequested)
        token.throwIfRequested()
    }

    @Test
    fun `请求后相位边界立刻抛取消`() {
        val token = ModImportCancellation()
        token.request()
        assertTrue(token.isRequested)
        try {
            token.throwIfRequested()
            fail("取消后必须抛 ModImportCancelledException")
        } catch (expected: ModImportCancelledException) {
            // 预期
        }
    }

    @Test
    fun `重复请求幂等 诊断只记一次`() {
        val diagnostics = mutableListOf<String>()
        val token = ModImportCancellation { diagnostics += it }
        token.request()
        token.request()
        token.request()
        assertTrue(token.isRequested)
        assertEquals("重复取消不应反复记诊断", 1, diagnostics.size)
    }

    @Test
    fun `跨线程请求可见 UI 线程取消 导入线程下一相位停`() {
        val token = ModImportCancellation()
        val requested = CountDownLatch(1)
        val worker = Thread({
            requested.await(5, TimeUnit.SECONDS)
            // 模拟导入线程停在某个相位边界
            try {
                token.throwIfRequested()
                fail("工作线程必须在边界抛出取消")
            } catch (expected: ModImportCancelledException) {
                // 预期
            }
        }, "test-import-worker")
        worker.start()
        token.request()
        requested.countDown()
        worker.join(5000)
        assertFalse("工作线程必须已退出", worker.isAlive)
    }

    @Test
    fun `两个令牌互不影响 不是全局单例`() {
        val a = ModImportCancellation()
        val b = ModImportCancellation()
        a.request()
        assertTrue(a.isRequested)
        assertFalse("另一次导入的令牌不许被连带取消", b.isRequested)
        b.throwIfRequested()
    }

    @Test
    fun `十个相位每个都在 enter 处检查取消`() {
        val stages = ModImportStage.values().toList()
        assertEquals("相位表应当是十段（加/删相位必须同步本用例）", 10, stages.size)
        val checked = mutableListOf<ModImportStage>()
        for (stage in stages) {
            val token = ModImportCancellation()
            val tracker = ModImportProgressTracker(sink = null, cancellation = token)
            token.request()
            try {
                tracker.enter(stage)
                fail("相位 $stage 的 enter 没有检查取消")
            } catch (expected: ModImportCancelledException) {
                checked += stage
            }
        }
        assertEquals("十个相位都要有取消检查", stages, checked)
    }

    @Test
    fun `未取消时十个相位依次进入不抛`() {
        val token = ModImportCancellation()
        val tracker = ModImportProgressTracker(sink = null, cancellation = token)
        for (stage in ModImportStage.values()) {
            tracker.enter(stage, items = 3)
            tracker.advance()
        }
        assertFalse(token.isRequested)
    }

    @Test
    fun `取消只在相位边界生效 阶段内推进不抛`() {
        val token = ModImportCancellation()
        val tracker = ModImportProgressTracker(sink = null, cancellation = token)
        tracker.enter(ModImportStage.UNPACK, items = 10)
        token.request()
        // 边界已过：阶段内的 advance/finishStage/complete 不再检查（安全点是边界，不是每次回调）
        tracker.advance()
        tracker.finishStage()
        tracker.complete()
    }

    @Test
    fun `没有令牌的进度发射器行为不变`() {
        val tracker = ModImportProgressTracker(sink = null)
        for (stage in ModImportStage.values()) tracker.enter(stage)
    }

    // ------------------------------------------------------------------
    // 封印（seal）：过了写盘边界，取消一律无效（判据②「取消过晚必须无效」）
    // ------------------------------------------------------------------

    @Test
    fun `seal 之后的请求无效 令牌不会被标成已取消`() {
        val diagnostics = mutableListOf<String>()
        val token = ModImportCancellation { diagnostics += it }
        token.seal()
        assertTrue(token.isSealed)
        token.request()
        assertFalse("过了写盘边界的取消请求不许登记", token.isRequested)
        assertEquals("幂等：重复 seal 只记一次", 1, diagnostics.count { it.contains("窗口已关闭") })
        assertTrue("过期请求要留诊断（排查用，不是错误）", diagnostics.any { it.contains("已过期") })
    }

    @Test
    fun `先请求后 seal 时已请求的取消一并作废`() {
        val token = ModImportCancellation()
        token.request()
        assertTrue(token.isRequested)
        token.seal()
        // 盘上已经改过了：此时再抛取消就是撒谎 —— 边界必须放行。
        token.throwIfRequested()
    }

    @Test
    fun `seal 之后所有相位边界都不再抛取消`() {
        val token = ModImportCancellation()
        token.request()
        token.seal()
        val tracker = ModImportProgressTracker(sink = null, cancellation = token)
        for (stage in ModImportStage.values()) tracker.enter(stage, items = 1)
    }

    @Test
    fun `seal 可重入 且不改变已取消事实的只读性`() {
        val token = ModImportCancellation()
        token.seal()
        token.seal()
        assertTrue("未请求过就 seal：isRequested 仍为 false", !token.isRequested)
        assertTrue(token.isSealed)
    }

    // ------------------------------------------------------------------
    // 父子令牌（批导入逐项）：封印各自独立，请求由父广播
    // ------------------------------------------------------------------

    @Test
    fun `父令牌的请求广播到子令牌的相位边界`() {
        val parent = ModImportCancellation()
        val child = ModImportCancellation(parent = parent)
        parent.request()
        assertTrue("子令牌必须看见父令牌的取消请求", child.isRequested)
        try {
            child.throwIfRequested()
            fail("父请求之下，子令牌的相位边界必须抛")
        } catch (expected: ModImportCancelledException) {
            // 预期
        }
    }

    @Test
    fun `子令牌的封印只作用于自己 不连坐兄弟与父`() {
        val parent = ModImportCancellation()
        val first = ModImportCancellation(parent = parent)
        val second = ModImportCancellation(parent = parent)
        first.seal()
        assertFalse("父令牌不被子令牌封印", parent.isSealed)
        assertFalse("兄弟令牌不被连坐", second.isSealed)

        parent.request()
        assertTrue("父已请求：第二项仍能看见取消", second.isRequested)
        // 第一项已经过写盘边界：即便父令牌随后请求，它也必须放行（那是它自己的窗口已关）。
        first.throwIfRequested()
        try {
            second.throwIfRequested()
            fail("第二项还没过写盘边界，必须照常可取消")
        } catch (expected: ModImportCancelledException) {
            // 预期
        }
    }
}
