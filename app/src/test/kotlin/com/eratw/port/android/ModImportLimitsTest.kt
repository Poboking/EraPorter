package com.eratw.port.android

import com.eratw.port.platform.storage.ModStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4：导入链体积上限的**单一真相**判据。
 *
 * 治的是改动前的自相矛盾：解包总闸 32 MiB、读取口 64 MiB、媒体 48 MiB（= 资源 16 + 音频 32）
 * ——后两者**永远不可达**，因为总量先被 32 MiB 卡死，「媒体超限」文案永远不会出现。
 *
 * 现在的关系写成两条可判的式子：
 * 1. **等式**：总闸 = 源预算 + 媒体预算，媒体预算 = 资源 + 音频（派生，不手写数字）；
 * 2. **不等式**：读取口 >= 总闸（压缩后不可能大于解压后，否则读取口会抢在解压闸前面拦人）。
 *
 * 反向证明：把总闸改回 32 MiB（`MAX_TOTAL_BYTES` 手写常量），第 1 条必红；把读取口降到
 * 32 MiB，第 2 条必红。
 */
class ModImportLimitsTest {

    // ------------------------------------------------------------------
    // 1. 等式：总闸 = 源 + 媒体，媒体 = 资源 + 音频
    // ------------------------------------------------------------------

    @Test
    fun `总闸等于源预算加媒体预算`() {
        assertEquals(
            "总闸必须是源预算与媒体预算之和（派生，不许手写）",
            ModImportLimits.SOURCE_TOTAL_BYTES + ModImportLimits.MEDIA_TOTAL_BYTES,
            ModImportLimits.ARCHIVE_TOTAL_BYTES,
        )
    }

    @Test
    fun `媒体预算等于资源加音频`() {
        assertEquals(
            "媒体预算必须是资源与音频分项之和（派生，不许手写）",
            ModImportLimits.RESOURCE_TOTAL_BYTES + ModImportLimits.SOUND_TOTAL_BYTES,
            ModImportLimits.MEDIA_TOTAL_BYTES,
        )
    }

    @Test
    fun `解包总闸与媒体分项同源`() {
        assertEquals(
            "ModZipGuard.MAX_TOTAL_BYTES 必须就是单一真相",
            ModImportLimits.ARCHIVE_TOTAL_BYTES,
            ModZipGuard.MAX_TOTAL_BYTES,
        )
        assertEquals(
            "媒体合计上限必须就是单一真相",
            ModImportLimits.MEDIA_TOTAL_BYTES,
            ModImportMediaAssets.MAX_MEDIA_TOTAL_BYTES,
        )
        assertEquals(
            "媒体资源分项必须与资源面同源",
            ModImportLimits.RESOURCE_TOTAL_BYTES,
            ModImportMediaAssets.MAX_RESOURCE_TOTAL_BYTES,
        )
        assertEquals(
            "资源面上限必须与单一真相同源",
            ModImportLimits.RESOURCE_TOTAL_BYTES,
            ModImportAssets.MAX_RESOURCE_TOTAL_BYTES,
        )
        assertEquals(
            "音频分项必须与单一真相同源",
            ModImportLimits.SOUND_TOTAL_BYTES,
            ModImportMediaAssets.MAX_SOUND_TOTAL_BYTES,
        )
    }

    // ------------------------------------------------------------------
    // 2. 分项可达：旧口径下这三条必然失败（分项 > 总闸）
    // ------------------------------------------------------------------

    @Test
    fun `每个分项预算都不超过总闸——否则那条上限永远不可达`() {
        val total = ModImportLimits.ARCHIVE_TOTAL_BYTES
        assertTrue(
            "资源分项 ${ModImportLimits.RESOURCE_TOTAL_BYTES} 超过总闸 $total ⇒ 不可达",
            ModImportLimits.RESOURCE_TOTAL_BYTES <= total,
        )
        assertTrue(
            "音频分项 ${ModImportLimits.SOUND_TOTAL_BYTES} 超过总闸 $total ⇒ 不可达",
            ModImportLimits.SOUND_TOTAL_BYTES <= total,
        )
        assertTrue(
            "媒体合计 ${ModImportLimits.MEDIA_TOTAL_BYTES} 超过总闸 $total ⇒ 不可达",
            ModImportLimits.MEDIA_TOTAL_BYTES <= total,
        )
        assertTrue(
            "源预算 ${ModImportLimits.SOURCE_TOTAL_BYTES} 超过总闸 $total ⇒ 不可达",
            ModImportLimits.SOURCE_TOTAL_BYTES <= total,
        )
    }

    // ------------------------------------------------------------------
    // 3. 不等式：读取口 >= 总闸
    // ------------------------------------------------------------------

    @Test
    fun `读取口不小于解压总闸`() {
        assertTrue(
            "读取口 ${ModStore.MAX_MOD_BYTES} 小于总闸 ${ModImportLimits.ARCHIVE_TOTAL_BYTES}" +
                " ⇒ 会在解压闸之前先拦人",
            ModImportLimits.readPortCoversArchive(),
        )
    }

    // ------------------------------------------------------------------
    // 4. 文案读数与闸同源（不许两处各写一个数）
    // ------------------------------------------------------------------

    @Test
    fun `总闸文案读数与实际闸值同源`() {
        val copy = ModImportCopy.ZH
        val rejected = ModZipGuard.Rejected(ModZipGuard.Reason.TOTAL_SIZE, "big.ERB", 0)
        val message = ModZipGuard.rejectMessage(copy, "huge.zip", rejected)

        val expectedMib = ModImportLimits.toMib(ModImportLimits.ARCHIVE_TOTAL_BYTES)
        assertTrue(
            "文案里的 MiB 读数必须等于闸值换算：期望 $expectedMib，实际 $message",
            message.contains(expectedMib.toString()),
        )
    }

    @Test
    fun `toMib 换算与闸常量一致`() {
        assertEquals(64L, ModImportLimits.toMib(ModImportLimits.ARCHIVE_TOTAL_BYTES))
        assertEquals(16L, ModImportLimits.toMib(ModImportLimits.SOURCE_TOTAL_BYTES))
        assertEquals(48L, ModImportLimits.toMib(ModImportLimits.MEDIA_TOTAL_BYTES))
    }

    // ------------------------------------------------------------------
    // 5. 旧口径的三个数被明确否证（写清「为什么原来错」，防回退）
    // ------------------------------------------------------------------

    @Test
    fun `旧口径的矛盾被显式否证`() {
        // 旧：总闸 32 MiB，媒体 48 MiB。若有人改回这组数，本条会红。
        val oldTotal = 32L * 1024L * 1024L
        val oldMedia = 48L * 1024L * 1024L
        assertTrue(
            "旧口径下媒体 $oldMedia > 总闸 $oldTotal，媒体上限不可达——这正是 D4 要修的",
            oldMedia > oldTotal,
        )
        // 现口径必须反过来：媒体 <= 总闸。
        assertTrue(
            "现口径媒体必须不大于总闸",
            ModImportLimits.MEDIA_TOTAL_BYTES <= ModImportLimits.ARCHIVE_TOTAL_BYTES,
        )
    }

    // ------------------------------------------------------------------
    // 6. 源面预算闸：边界翻转 + 措辞不混整包口径
    // ------------------------------------------------------------------

    @Test
    fun `源面预算闸恰在 16 MiB 边界翻转`() {
        assertNull(
            "恰好等于上限不算超（闸语义是「大于」才拒）",
            ModImportLimits.sourceBudgetViolation(ModImportLimits.SOURCE_TOTAL_BYTES),
        )
        assertTrue(
            "多一个字节必须拒",
            ModImportLimits.sourceBudgetViolation(ModImportLimits.SOURCE_TOTAL_BYTES + 1) != null,
        )
    }

    @Test
    fun `源面预算拒绝原因只点源面口径、不混整包说法`() {
        val reason = ModImportLimits.sourceBudgetViolation(ModImportLimits.SOURCE_TOTAL_BYTES + 1)
            ?: throw AssertionError("越限必须给出原因")
        assertTrue("必须点明「源文件合计」：$reason", reason.contains("源文件合计"))
        assertTrue("必须点明「源面上限」：$reason", reason.contains("源面上限"))
        assertFalse("不得混入整包口径（玩家会以为要缩包）", reason.contains("整包"))
    }
}
