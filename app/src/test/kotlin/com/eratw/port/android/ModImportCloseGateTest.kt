package com.eratw.port.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1「关闭覆盖层二次确认」的按钮状态机（纯 JVM，无 Compose）。
 *
 * 断言口径：导入中关覆盖层必须先问；「后台继续」只关不停；「取消导入」关 + 请求取消；
 * 问着没选时再点关闭不叠加、不产生副作用；取消请求幂等。反向证明锚：把
 * `requestDismiss` 里的 `importing` 判据摘掉（恒直接关），「导入中先问不关」与
 * 「问着再点仍停在问」两条必红 —— 那就退化成「静默关掉、导入后台跑」的老行为。
 */
class ModImportCloseGateTest {

    private fun gate(): Pair<ModImportCloseGate, ModImportCancellation> {
        val token = ModImportCancellation()
        return ModImportCloseGate(token) to token
    }

    @Test
    fun `非导入中直接关 不问`() {
        val (gate, token) = gate()
        assertTrue("没在导入时点关闭应当立刻关掉", gate.requestDismiss(importing = false))
        assertFalse("不该弹确认框", gate.promptVisible)
        assertFalse("没在导入，取消令牌不许被请求", token.isRequested)
    }

    @Test
    fun `导入中先问 不关`() {
        val (gate, _) = gate()
        assertFalse("导入中关覆盖层必须先问，不许直接关", gate.requestDismiss(importing = true))
        assertTrue("确认框要显示", gate.promptVisible)
    }

    @Test
    fun `后台继续 关覆盖层但不停导入`() {
        val (gate, token) = gate()
        gate.requestDismiss(importing = true)
        assertTrue("选了后台继续，就可以关覆盖层", gate.choose(ModImportCloseChoice.KEEP_RUNNING))
        assertFalse("确认框收起", gate.promptVisible)
        assertFalse("后台继续不许取消导入", token.isRequested)
    }

    @Test
    fun `取消导入 关覆盖层并请求取消`() {
        val (gate, token) = gate()
        gate.requestDismiss(importing = true)
        assertTrue(gate.choose(ModImportCloseChoice.CANCEL_IMPORT))
        assertFalse(gate.promptVisible)
        assertTrue("取消导入必须请求取消令牌", token.isRequested)
    }

    @Test
    fun `重复取消只请求一次`() {
        val diagnostics = mutableListOf<String>()
        val token = ModImportCancellation { diagnostics += it }
        val gate = ModImportCloseGate(token)
        gate.requestDismiss(importing = true)
        gate.choose(ModImportCloseChoice.CANCEL_IMPORT)
        gate.choose(ModImportCloseChoice.CANCEL_IMPORT)
        assertEquals("取消请求是幂等的，诊断只该有一条", 1, diagnostics.size)
    }

    @Test
    fun `问着没选时再点关闭 仍停在问 不叠加`() {
        val (gate, token) = gate()
        assertFalse(gate.requestDismiss(importing = true))
        assertFalse("再点一次也还是问，不许关", gate.requestDismiss(importing = true))
        assertTrue(gate.promptVisible)
        assertFalse("还没选，不许请求取消", token.isRequested)
    }

    @Test
    fun `关掉覆盖层后复位 下一次打开重新开始`() {
        val (gate, _) = gate()
        gate.requestDismiss(importing = true)
        gate.choose(ModImportCloseChoice.KEEP_RUNNING)
        gate.reset()
        assertFalse("复位后确认框不在位", gate.promptVisible)
        assertTrue("下一次非导入中打开可以直接关", gate.requestDismiss(importing = false))
    }
}
