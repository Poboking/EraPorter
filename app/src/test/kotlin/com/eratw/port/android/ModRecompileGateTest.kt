package com.eratw.port.android

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 防遗漏用例 · 第三入口（重新编译）：A-4 裁定把 `RECOMPILE` 补进 `Writer` 后，重编入口
 * 必须**先抢闸再动盘**。
 *
 * 断言口径（「先占住闸再调该入口 ⇒ 必须被拒且给可辨结果」）：
 * - 别的入口持闸时调 `ModRecompiler.recompile` ⇒ `Skipped(SKIP_REASON_RT2_BUSY)`、
 *   `gameRoot` 下一个字节都不多、闸仍归原持有者；
 * - 闸空闲时同一调用照常走原路径（这里用空 gameRoot 拿 `.sources` 缺失的 Skipped 证明
 *   没有误判忙态），退出后闸归还；
 * - 同名入口自己占着闸时重入也被拒 —— 证明重编用的是自己的 owner 标签，不是「谁都能过」。
 *
 * 反向证明锚：把 `recompile` 的 `withWriter(...)` 摘回直调 `recompileWith(...)`，
 * 前两条必红（闸被占却照跑，`Skipped.reason` 变成 `.sources` 缺失）。
 */
class ModRecompileGateTest {

    private val packageId = "kojo-abcdef12"

    private fun emptyGameRoot() = Files.createTempDirectory("rt2-gate-recompile").toFile()

    @Test
    fun `别的入口持闸时重编被拒 且盘面零改动`() {
        val root = emptyGameRoot()
        val gate = RT2_WRITE_GATE
        try {
            assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.SAF_IMPORT))
            val result = ModRecompiler.recompile(root, packageId)
            assertTrue("必须是重编的独立闲态出口，实为 $result", result is RecompileResult.Skipped)
            assertEquals(
                ModRecompiler.SKIP_REASON_RT2_BUSY,
                (result as RecompileResult.Skipped).reason,
            )
            assertEquals("闸仍归原持有者", ModRt2WriteGate.Writer.SAF_IMPORT, gate.owner())
            assertFalse("被拒的重编不许建 mods 目录", java.io.File(root, "mods").exists())
        } finally {
            gate.release(ModRt2WriteGate.Writer.SAF_IMPORT)
            root.deleteRecursively()
        }
    }

    @Test
    fun `闸空闲时重编照常走原路径 且退出后归还`() {
        val root = emptyGameRoot()
        val gate = RT2_WRITE_GATE
        try {
            val result = ModRecompiler.recompile(root, packageId)
            assertTrue(result is RecompileResult.Skipped)
            val reason = (result as RecompileResult.Skipped).reason
            assertTrue("空包应走源缺失路径，实为 $reason", reason.contains(".sources"))
            assertNull("正常出口必须归还闸", gate.owner())
        } finally {
            gate.release(ModRt2WriteGate.Writer.RECOMPILE)
            root.deleteRecursively()
        }
    }

    @Test
    fun `重编入口自己持闸时重入也被拒`() {
        val root = emptyGameRoot()
        val gate = RT2_WRITE_GATE
        try {
            assertTrue(gate.tryEnter(ModRt2WriteGate.Writer.RECOMPILE))
            val result = ModRecompiler.recompile(root, packageId)
            assertEquals(
                ModRecompiler.SKIP_REASON_RT2_BUSY,
                (result as RecompileResult.Skipped).reason,
            )
            assertEquals(ModRt2WriteGate.Writer.RECOMPILE, gate.owner())
        } finally {
            gate.release(ModRt2WriteGate.Writer.RECOMPILE)
            root.deleteRecursively()
        }
    }
}
