package com.eratw.port.android.market

import com.eratw.port.android.ModRt2WriteGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「装进游戏」入口的纯判据（A-4 ③）：市场侧单飞闸与 `mods/rt2` 写闸任一占着就不许开始。
 *
 * 反向证明锚：把 [bridgeImportAllowed] 的 `&& !rt2Busy` 摘掉，`rt2 写闸被占` 两条必红；
 * 把 `installingKey == null` 摘掉，`市场侧忙` 两条必红。两条判据合起来才是「同一时刻
 * 只有一条链写同一批正式名」。
 */
class MarketBridgeGateTest {

    private val idle = MarketViewModel.initial("0.0-test")

    @Test
    fun `两把闸都空闲 才放行`() {
        assertTrue(bridgeImportAllowed(installingKey = null, rt2Busy = false))
        assertTrue(MarketBridgeUi.bridgeImportEnabled(idle, rt2Busy = false))
    }

    @Test
    fun `rt2 写闸被占时 即使市场侧空闲也不放行`() {
        assertFalse(bridgeImportAllowed(installingKey = null, rt2Busy = true))
        assertFalse(MarketBridgeUi.bridgeImportEnabled(idle, rt2Busy = true))
    }

    @Test
    fun `市场侧忙时不放行`() {
        val busy = idle.copy(installingKey = "kind/id")
        assertFalse(bridgeImportAllowed(installingKey = "kind/id", rt2Busy = false))
        assertFalse(MarketBridgeUi.bridgeImportEnabled(busy, rt2Busy = false))
    }

    @Test
    fun `两把闸同时被占仍不放行`() {
        val busy = idle.copy(installingKey = "kind/id")
        assertFalse(bridgeImportAllowed(installingKey = "kind/id", rt2Busy = true))
        assertFalse(MarketBridgeUi.bridgeImportEnabled(busy, rt2Busy = true))
    }

    @Test
    fun `写闸的真实读数接进判据后语义一致`() {
        val gate = ModRt2WriteGate()
        assertTrue(bridgeImportAllowed(installingKey = null, rt2Busy = gate.isBusy))
        assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
        assertFalse(bridgeImportAllowed(installingKey = null, rt2Busy = gate.isBusy))
        gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
        assertTrue(bridgeImportAllowed(installingKey = null, rt2Busy = gate.isBusy))
    }
}
