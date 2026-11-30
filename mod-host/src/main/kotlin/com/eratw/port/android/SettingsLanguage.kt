package com.eratw.port.android

import com.eratw.port.core.config.ConfigClampLanguage

/**
 * 设置页的显示语言（**只作用于设置页**，游戏画面与其它壳层界面不跟随）。
 *
 * 三档对应三种可取到的真实文本：
 *   * [ZH] —— 原版 `lang.emuera-zhs.xml` 的简中译文 + app 侧兜底表；
 *   * [EN] —— 原版没有 `lang.emuera-eng.xml`（语料 `lang/` 下只有 zhs），条目名取
 *     `emuera.config` 的**英文键名**（`ConfigSpec.enLabel`），壳层文案用本表英文；
 *   * [JA] —— 原版日语基准：设置页标签取 `Lang.cs` 的 `UI.ConfigDialog.*`（`pageJaLabel`），
 *     没有页面标签的条目回落配置键原文（`ConfigSpec.jpLabel`）。
 *
 * 切语言只换显示，不改 `emuera.config`、不重开游戏、不碰系统 Locale。
 *
 * @property stored SharedPreferences 里的稳定值（改显示名不能让已存偏好失效）
 * @property nativeName 语言名本身（语言卡片上永远用母语显示：简体中文 / English / 日本語）
 */
enum class SettingsLanguage(val stored: String, val nativeName: String) {
    ZH("zh", "简体中文"),
    EN("en", "English"),
    JA("ja", "日本語"),
    ;

    /** 夹取提示（原版 `Lang.MessageBox.*`）的同语种列。 */
    val clampLanguage: ConfigClampLanguage
        get() = when (this) {
            ZH -> ConfigClampLanguage.CHINESE_SIMPLIFIED
            EN -> ConfigClampLanguage.ENGLISH
            JA -> ConfigClampLanguage.JAPANESE
        }

    companion object {
        /** 默认：简体中文（与改动前逐字一致）。 */
        val DEFAULT: SettingsLanguage = ZH

        fun fromStored(value: String?): SettingsLanguage =
            entries.firstOrNull { it.stored == value } ?: DEFAULT
    }
}
