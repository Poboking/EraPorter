package com.eratw.port.android

import android.content.Context

/**
 * 壳层品牌配置的运行期读口（SHELL-PROFILE）。
 *
 * 值由 `pack_release.py --shell-profile` 经 Gradle `resValue` 烙进 resources.arsc，
 * 无配置时为 `eraTW` / 空覆盖 / `full`，与引入本机制前的字面量逐字一致。
 * 只给 app 宿主用：不进 core-vm，不参与引擎档判定，不碰存档与 Mod 语义。
 */
internal object ShellBrand {
    private const val DEFAULT_GAME_NAME = "eraTW"
    private const val MODE_BASIC = "basic"
    private const val VALUE_TRUE = "true"

    /** 配置文件指定的游戏名；基础教程用它替换所有 eraTW 语料专名。 */
    fun gameName(context: Context): String =
        context.getString(R.string.shell_game_name).ifBlank { DEFAULT_GAME_NAME }

    /** 加载页两版共用的标题覆盖；空串 = 沿用原三语表。 */
    fun loadingHeadline(context: Context): String =
        context.getString(R.string.shell_loading_headline)

    /** 加载页进度说明覆盖；空串 = 沿用原三语表。 */
    fun loadingDetail(context: Context): String =
        context.getString(R.string.shell_loading_detail)

    /** 第三方包默认走中性基础教程；eraTW 无配置时走原七页。 */
    fun useBasicTutorial(context: Context): Boolean =
        context.getString(R.string.shell_tutorial_mode) == MODE_BASIC

    /**
     * 整页适配（`profile.json` 的 `fitWindow`）：语料按自己的窗口尺寸画的整页排版
     * （eratk 的标题页 / 剧本表 / 势力图）要整页可见，字号就得压到「语料窗口行数」排得下。
     * 缺省 false ⇒ View 收 `applyFitGameRows(0)`，版面与引入本档前逐值相同。
     */
    fun fitGameWindow(context: Context): Boolean =
        context.getString(R.string.shell_fit_window) == VALUE_TRUE

    /**
     * 本游戏的默认正文字体族名（`profile.json` 的 `defaultFont`，如 eratk 的 `UmePlus Gothic`）；
     * 空串 = 没配，渲染层用内建默认族 Sarasa Mono SC。
     *
     * 由 [EratwApplication.onCreate] 交给 `BundledFontFamilies.setDefaultFamilyOverride`：
     * 语料 `emuera.config` 里没选字体 / 写了未知名 / 写了 PC 原版字体别名（`ＭＳ ゴシック` 等）
     * 时都落这一族。设置页据此显示「尽量只用默认字体」的提醒（见 `SettingsActivity` 的 FontCard）。
     */
    fun defaultFont(context: Context): String =
        context.getString(R.string.shell_default_font)

    /**
     * 本游戏默认字号（`profile.json` 的 `defaultFontSize`）；0 = 没配（功能关闭）。
     * 值的实际落地走原版引擎 `emuera.config` 的 `FONT SIZE`：构建期校准随包配置，
     * 老盘由 [PortFactoryConfig.configValueMigrations] 一次性迁移；玩家可在设置页改。
     */
    fun defaultFontSize(context: Context): Int =
        context.getString(R.string.shell_default_font_size).toIntOrNull() ?: 0

    /** 本游戏默认行高（`profile.json` 的 `defaultLineHeight`）；0 = 没配（功能关闭）。 */
    fun defaultLineHeight(context: Context): Int =
        context.getString(R.string.shell_default_line_height).toIntOrNull() ?: 0
}
