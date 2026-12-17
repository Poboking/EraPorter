package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「每游戏默认字体」（SHELL-PROFILE `defaultFont`）的**接线哨兵**。
 *
 * 这条链有四个环节，任何一环被删/被改成常量，后果是静默的（eratk 的 `ＭＳ ゴシック`
 * 会悄悄落回 Sarasa，地图/字符画错格，单测面看不出来）：
 *
 * 1. `ports/<port>/profile.json` 配 `defaultFont`（eratk = `UmePlus Gothic`，MS Gothic 的
 *    同格宽合法替身 — MS Gothic 本身是微软专有字体，不能再分发）；
 * 2. `devtools/shell_profile.py` 把 `defaultFont` 投影成 `-PeratwDefaultFont=…`
 *    （python 侧有 `devtools/test_shell_profile.py` 钉）；
 * 3. `app/build.gradle.kts` 把它烙成 `R.string.shell_default_font`，`ShellBrand.defaultFont`
 *    读它；
 * 4. `EratwApplication.onCreate` 在**任何界面/渲染尺创建之前**调
 *    `BundledFontFamilies.setDefaultFamilyOverride(...)`；`FontCard` 顶部的提醒与
 *    `AndroidFontWidthRuler` 的缺省族都跟着这份覆盖走。
 *
 * 照 [QolGateWireTest] 的源码面口径（app 的 JVM 单测实例化不了 Application/Activity）。
 */
class ShellDefaultFontWireTest {

    private fun sourceOf(relative: String): String {
        val candidates = listOf(File(relative), File("../$relative"), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relative（试了 ${candidates.joinToString { it.path }}）")
        // 仓里是 CRLF 工作树：多行锚点先归一再比。
        return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `壳层默认字体从 profile 一路接到 Application`() {
        val gradle = sourceOf("app/build.gradle.kts")
        assertTrue(
            "build.gradle.kts 必须读 -PeratwDefaultFont（缺省空串 = 不覆盖）",
            gradle.contains("providers.gradleProperty(\"eratwDefaultFont\")"),
        )
        assertTrue(
            "build.gradle.kts 必须把 shell_default_font 烙成资源",
            gradle.contains("resValue(\"string\", \"shell_default_font\", shellDefaultFont)"),
        )
        val brand = sourceOf("src/main/kotlin/com/eratw/port/android/ShellBrand.kt")
        assertTrue(
            "ShellBrand.defaultFont(context) 必须读 shell_default_font",
            brand.contains("R.string.shell_default_font"),
        )
        val app = sourceOf("src/main/kotlin/com/eratw/port/android/EratwApplication.kt")
        assertTrue(
            "EratwApplication.onCreate 必须把 ShellBrand.defaultFont 交给 BundledFontFamilies",
            app.contains("BundledFontFamilies.setDefaultFamilyOverride(ShellBrand.defaultFont(this))"),
        )
        // 装配必须在崩溃取证之后、StrictMode 之前 —— 总之必须留在 onCreate 的同步段里，
        // 不许挪进某个 Activity（晚于首个 View 就来不及了：宽度缓存已经按旧默认族建好）。
        val onAppCreate = app.indexOf("override fun onCreate()")
        val wire = app.indexOf("BundledFontFamilies.setDefaultFamilyOverride(")
        assertTrue("onCreate 同步段里必须装配默认字体", onAppCreate in 0 until wire)
    }

    @Test
    fun `eratk 的 profile 配了默认字体而其他 port 不配`() {
        val eratk = sourceOf("ports/eratk/profile.json")
        assertTrue(
            "eratk 的 profile.json 必须把 defaultFont 配成 UmePlus Gothic（MS Gothic 的同格宽替身）",
            eratk.contains("\"defaultFont\": \"UmePlus Gothic\""),
        )
    }

    @Test
    fun `设置页提醒与渲染尺缺省族都跟着覆盖走`() {
        val settings = sourceOf("src/main/kotlin/com/eratw/port/android/SettingsActivity.kt")
        assertTrue(
            "FontCard 必须读 ShellBrand.defaultFont 决定显不显示「尽量只用默认字体」的提醒",
            settings.contains("val shellDefaultFont = ShellBrand.defaultFont(LocalContext.current)"),
        )
        assertTrue(
            "提醒文案走 SettingsStrings.fontGameDefaultHint（三语表，不许内联字面量）",
            settings.contains("text.fontGameDefaultHint("),
        )
        val ruler = sourceOf(
            "render-canvas/src/main/kotlin/com/eratw/port/render/canvas/AndroidFontWidthRuler.kt",
        )
        assertTrue(
            "宽度尺的缺省族必须现取 BundledFontFamilies.default（静态常量会吃掉每游戏覆盖）",
            ruler.contains("BundledFontFamilies.default.family"),
        )
        assertTrue(
            "宽度尺不得再钉死 DEFAULT_FAMILY 常量",
            !ruler.contains("BundledFontFamilies.DEFAULT_FAMILY"),
        )
    }
}