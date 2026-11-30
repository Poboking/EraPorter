package com.eratw.port.android.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 封面接线判据：渲染侧最后一判（MarketUi.MarketCover）。
 *
 * 真源封面闸在 MarketVerifierImpl（:57-67），缺席/不合格的 coverUrl 已被抹成 null；
 * 本闸只保证「交给图片层的必是 http(s)，否则占位」，绝不把 file:// / 相对路径 / 空串
 * 漏给图片层（FileUriExposed / 崩溃入口）。
 */
class MarketCoverTest {

    @Test
    fun `空与空白 url 回落占位`() {
        assertTrue(MarketCover.decision(null) is MarketCover.Decision.Placeholder)
        assertTrue(MarketCover.decision("") is MarketCover.Decision.Placeholder)
        assertTrue(MarketCover.decision("   ") is MarketCover.Decision.Placeholder)
    }

    @Test
    fun `http 与 https 可取 大小写不敏感`() {
        val a = MarketCover.decision("https://example.com/a.png")
        assertTrue(a is MarketCover.Decision.Render)
        assertEquals("https://example.com/a.png", (a as MarketCover.Decision.Render).url)
        assertTrue(MarketCover.decision("HTTP://EXAMPLE.COM/cover.webp") is MarketCover.Decision.Render)
    }

    @Test
    fun `file 与相对路径一律占位`() {
        assertTrue(MarketCover.decision("file:///sdcard/a.png") is MarketCover.Decision.Placeholder)
        assertTrue(MarketCover.decision("content://media/1") is MarketCover.Decision.Placeholder)
        assertTrue(MarketCover.decision("covers/a.png") is MarketCover.Decision.Placeholder)
        assertTrue(MarketCover.decision("ftp://example.com/a.png") is MarketCover.Decision.Placeholder)
    }

    @Test
    fun `可渲染 url 去掉首尾空白`() {
        val d = MarketCover.decision("  https://example.com/b.png  ")
        assertTrue(d is MarketCover.Decision.Render)
        assertEquals("https://example.com/b.png", (d as MarketCover.Decision.Render).url)
    }
}
