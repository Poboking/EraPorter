package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 加载页「主标题 = 打包的游戏名 + EraPorter 品牌行」的接线闸。
 *
 * 背景：两版加载屏的主标题原来是硬编码的 `eraThe World`——EraPorter 批量出 18 款游戏时，
 * 每款包的首屏都写着同一个 eraTW 专名，玩家分不清装的是哪一款。现在主标题取
 * [ShellBrand.gameName]（profile.json 的 `gameName` 经 resValue 烙进 `shell_game_name`），
 * 下面固定加一行 [PortraitShellCopy.porterTagline]。
 *
 * 本表钉三件事：
 * 1. 纯函数去重：profile 缺省 headline 就是 `― 游戏名 ―`，主标题已显示游戏名，不能再重复；
 * 2. 源码面：两版 Composable 都必须走品牌取口，`eraThe World` 字面量不许回流；
 * 3. 文案面：中文档品牌行逐字等于产品文案。
 */
class ShellLoadingBrandTest {

    private fun repoFile(relative: String): File =
        listOf(File("../$relative"), File(relative), File("../../$relative"))
            .firstOrNull { it.isFile }
            ?: error("找不到仓库文件 $relative（cwd=${System.getProperty("user.dir")}）")

    @Test
    fun `profile 缺省 headline 与游戏名同形时不重复显示`() {
        // shell_profile.py:94 的回落句式 `― {game_name} ―`
        assertEquals("", loadingHeadlineForDisplay("eraAV", "― eraAV ―"))
        assertEquals("", loadingHeadlineForDisplay("eratw画蛇添足版4.980", "― eratw画蛇添足版4.980 ―"))
        // 破折号还可能是 em dash / 半角连字符，比较前都要剥掉
        assertEquals("", loadingHeadlineForDisplay("Rorona", "— Rorona —"))
        assertEquals("", loadingHeadlineForDisplay("Rorona", "  rorona  "))
    }

    @Test
    fun `带额外信息的 headline 与缺省三语文案照旧显示`() {
        // 自定义覆盖（版本号、汉化说明）不与游戏名同形，不能吞掉
        assertEquals("― eraAV 汉化版 ―", loadingHeadlineForDisplay("eraAV", "― eraAV 汉化版 ―"))
        // eraTW 无 profile 覆盖时仍走原三语文案
        assertEquals(
            PortraitShellCopy.ZH.loadingPixelHeadline,
            loadingHeadlineForDisplay("eraTW", PortraitShellCopy.ZH.loadingPixelHeadline),
        )
        assertEquals(
            PortraitShellCopy.EN.loadingModernHeadline,
            loadingHeadlineForDisplay("eraTW", PortraitShellCopy.EN.loadingModernHeadline),
        )
    }

    @Test
    fun `空 headline 不渲染`() {
        assertEquals("", loadingHeadlineForDisplay("eraAV", ""))
        assertEquals("", loadingHeadlineForDisplay("eraAV", "   "))
    }

    @Test
    fun `两版加载屏主标题都取游戏名，eraThe World 字面量不许回流`() {
        val shellUi = repoFile("app/src/main/kotlin/com/eratw/port/android/ShellUi.kt").readText()
        assertFalse(
            "加载页主标题不许再硬编码 eraThe World（旧 UI 赋值形态 `text = \"eraThe World\"`）",
            shellUi.contains("text = \"eraThe World\""),
        )
        // 两版（像素风 / 现代风）各取一次游戏名
        assertEquals(
            "两版加载覆盖层都要取 ShellBrand.gameName(context)",
            2,
            shellUi.split("val gameName = ShellBrand.gameName(context)").size - 1,
        )
        assertEquals(
            "两版都要显示 Porter 品牌行",
            2,
            shellUi.split("text = copy.porterTagline").size - 1,
        )
        assertEquals(
            "两版都要走 headline 去重口",
            2,
            shellUi.split("loadingHeadlineForDisplay(gameName, copy.loading").size - 1,
        )
    }

    @Test
    fun `中文品牌行逐字等于产品文案`() {
        assertTrue(PortraitShellCopy.ZH.porterTagline == "使用EraPorter进行安卓移植并适配")
        // 三档都非空且互不相同（形状闸另钉；这里钉「不是空壳占位」）
        assertTrue(PortraitShellCopy.EN.porterTagline.isNotBlank())
        assertTrue(PortraitShellCopy.JA.porterTagline.isNotBlank())
        assertTrue(PortraitShellCopy.ZH.porterTagline != PortraitShellCopy.EN.porterTagline)
        assertTrue(PortraitShellCopy.ZH.porterTagline != PortraitShellCopy.JA.porterTagline)
    }
}
