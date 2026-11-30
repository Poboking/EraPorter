package com.eratw.port.android.hybrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖层提交门禁的纯 JVM 钉子（HYBRID-REFACTOR-1 壳层收口）。
 *
 * 覆盖层按钮/输入必须与输入条共用一条提交链：宿主在否 → 可提交否 → 贴底 → 提交。顺序与
 * 「被拦下时不许贴底」是语义，不是实现细节；这四条用例把每个短路点单独钉住。
 */
class HybridOverlaySubmitterTest {

    /** 无宿主：提交是空转，连 canSubmit 都不该问。 */
    @Test
    fun missingHostShortCircuitsEverything() {
        var canSubmitCalls = 0
        var snaps = 0
        val submitted = mutableListOf<String>()
        val submitter = HybridOverlaySubmitter(
            hasHost = { false },
            canSubmit = { canSubmitCalls += 1; true },
            snapToBottom = { snaps += 1 },
            submitButton = { submitted += it },
        )

        assertFalse(submitter.submit("1001"))
        assertEquals(0, canSubmitCalls)
        assertEquals(0, snaps)
        assertTrue(submitted.isEmpty())
    }

    /** 不可提交（加载中 / 等待按键 / 失败屏）：不许贴底，也不许提交。 */
    @Test
    fun notSubmittableStopsBeforeSnapping() {
        var snaps = 0
        val submitted = mutableListOf<String>()
        val submitter = HybridOverlaySubmitter(
            hasHost = { true },
            canSubmit = { false },
            snapToBottom = { snaps += 1 },
            submitButton = { submitted += it },
        )

        assertFalse(submitter.submit("1001"))
        assertEquals(0, snaps)
        assertTrue(submitted.isEmpty())
    }

    /** 正常路径：先贴底再提交，且文本原样透传（输入栏镜像与二次 canSubmit 在 submit 回调里）。 */
    @Test
    fun happyPathSnapsThenSubmitsTheSameText() {
        val order = mutableListOf<String>()
        val submitter = HybridOverlaySubmitter(
            hasHost = { true },
            canSubmit = { order += "canSubmit"; true },
            snapToBottom = { order += "snap" },
            submitButton = { order += "submit:" + it },
        )

        assertTrue(submitter.submit(" [9999] "))
        assertEquals(listOf("canSubmit", "snap", "submit: [9999] "), order)
    }

    /** 覆盖层按钮的真值也走同一条链：一次点击 = 一次提交，不重复。 */
    @Test
    fun oneCallSubmitsExactlyOnce() {
        val submitted = mutableListOf<String>()
        val submitter = HybridOverlaySubmitter(
            hasHost = { true },
            canSubmit = { true },
            snapToBottom = {},
            submitButton = { submitted += it },
        )

        assertTrue(submitter.submit("2000"))
        assertEquals(listOf("2000"), submitted)
    }
}
