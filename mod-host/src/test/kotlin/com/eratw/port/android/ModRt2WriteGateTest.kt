package com.eratw.port.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `mods/rt2/` 写闸的确定性语义（A-4）。
 *
 * 断言口径：闸只回答「现在能不能进」，不排队、不抢占、不隐式重入。反向证明锚：把
 * `tryEnter` 的 CAS 改成恒真（`holder.set(owner); true`），下面
 * 「两路并发只有一个成功」「同 owner 重入也失败」「被占后再进失败」三条必红 ——
 * 闸就退化成装饰（两条入口都能同时写同一批正式名）。
 */
class ModRt2WriteGateTest {

    private fun gate(): ModRt2WriteGate = ModRt2WriteGate()

    @Test
    fun `两路并发 tryEnter 恰好一个成功`() {
        val gate = gate()
        val barrier = CyclicBarrier(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = (0 until 2).map { index ->
                pool.submit<Boolean> {
                    val owner = if (index == 0) {
                        ModRt2WriteGate.Writer.SAF_IMPORT
                    } else {
                        ModRt2WriteGate.Writer.MARKET_BRIDGE
                    }
                    barrier.await(5, TimeUnit.SECONDS)
                    start.await(5, TimeUnit.SECONDS)
                    gate.tryEnter(owner)
                }
            }
            start.countDown()
            val wins = results.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals("两路同时只该有一路成功，实际 $wins", 1, wins.count { it })
            assertTrue("成功后闸必须被占", gate.isBusy)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `被占后另一路失败且不夺权`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        assertFalse(gate.tryEnter(ModRt2WriteGate.Writer.MARKET_BRIDGE))
        assertEquals(ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
        assertTrue(gate.isBusy)
    }

    @Test
    fun `同一 owner 重入也失败`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        assertFalse(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        assertEquals(ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
    }

    @Test
    fun `release 后另一路可以进入`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
        assertNull(gate.owner())
        assertFalse(gate.isBusy)
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.MARKET_BRIDGE))
        assertEquals(ModRt2WriteGate.Writer.MARKET_BRIDGE, gate.owner())
    }

    @Test
    fun `非持有者 release 是 no-op 不清闸`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        gate.release(ModRt2WriteGate.Writer.MARKET_BRIDGE)
        assertEquals(ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
        assertTrue(gate.isBusy)
        // 持有者仍然释放得掉（非持有者的误操作没把闸留在「半清」态）
        gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
        assertNull(gate.owner())
    }

    @Test
    fun `空闲闸上 release 不会伪造占用`() {
        val gate = gate()
        gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
        assertNull(gate.owner())
        assertFalse(gate.isBusy)
    }

    @Test
    fun `withWriter 抢到闸时跑主体 退出后归还`() {
        val gate = gate()
        val outcome = gate.withWriter(
            ModRt2WriteGate.Writer.RECOMPILE,
            onBusy = { "busy" },
        ) {
            assertEquals(ModRt2WriteGate.Writer.RECOMPILE, gate.owner())
            "done"
        }
        assertEquals("done", outcome)
        assertNull(gate.owner())
    }

    @Test
    fun `withWriter 抢不到闸时跑忙态出口 主体一次都不跑`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        var blockRuns = 0
        val outcome = gate.withWriter(
            ModRt2WriteGate.Writer.MARKET_BRIDGE,
            onBusy = { "busy" },
        ) {
            blockRuns += 1
            "done"
        }
        assertEquals("busy", outcome)
        assertEquals("忙态出口下主体不许跑", 0, blockRuns)
        assertEquals(ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
        gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
    }

    @Test
    fun `withWriter 主体抛异常也会归还闸`() {
        val gate = gate()
        val failure = runCatching {
            gate.withWriter(ModRt2WriteGate.Writer.SAF_IMPORT, onBusy = { error("不该走忙态") }) {
                error("主体炸了")
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertNull("异常出口必须归还闸，否则永久占用", gate.owner())
    }

    @Test
    fun `withWriterAsync 抢到闸时先跑起跑前一步 再在后台跑主体并归还`() {
        val gate = gate()
        val order = mutableListOf<String>()
        val done = CountDownLatch(1)
        val admitted = gate.withWriterAsync(
            ModRt2WriteGate.Writer.SAF_IMPORT,
            threadName = "test-rt2-writer",
            onBusy = { order += "busy" },
            beforeLaunch = {
                order += "before"
                assertEquals("起跑前一步必须已在闸内", ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
            },
        ) {
            order += "block"
            done.countDown()
        }
        assertTrue(admitted)
        assertTrue("后台主体必须跑", done.await(5, TimeUnit.SECONDS))
        assertTrue("起跑前一步先于主体", order.indexOf("before") < order.indexOf("block"))
        awaitIdle(gate)
    }

    @Test
    fun `withWriterAsync 抢不到闸时起跑前一步与主体都不跑`() {
        val gate = gate()
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.MARKET_BRIDGE))
        var launched = 0
        var busy = 0
        val admitted = gate.withWriterAsync(
            ModRt2WriteGate.Writer.SAF_IMPORT,
            threadName = "test-rt2-writer",
            onBusy = { busy += 1 },
            beforeLaunch = { launched += 1 },
        ) {
            launched += 1
        }
        assertFalse(admitted)
        assertEquals("忙态出口必须跑一次", 1, busy)
        assertEquals("没抢到闸不许推进任何状态", 0, launched)
        assertEquals(ModRt2WriteGate.Writer.MARKET_BRIDGE, gate.owner())
        gate.release(ModRt2WriteGate.Writer.MARKET_BRIDGE)
    }

    @Test
    fun `withWriterAsync 主体抛异常也会归还闸`() {
        val gate = gate()
        val done = CountDownLatch(1)
        val admitted = gate.withWriterAsync(
            ModRt2WriteGate.Writer.SAF_IMPORT,
            threadName = "test-rt2-writer",
            onBusy = { error("不该走忙态") },
        ) {
            done.countDown()
            error("后台主体炸了")
        }
        assertTrue(admitted)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        awaitIdle(gate)
    }

    /** 线程收尾归还闸是「最终一致」：等一小段时间再断言，避免与后台 finally 抢拍。 */
    private fun awaitIdle(gate: ModRt2WriteGate) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (gate.owner() != null && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertNull("后台线程收尾必须归还闸", gate.owner())
    }
}
