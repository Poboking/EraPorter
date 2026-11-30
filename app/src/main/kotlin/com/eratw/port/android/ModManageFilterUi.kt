package com.eratw.port.android

/**
 * Mod 管理列表的视图筛选（Wave 2F 自 SettingsActivity.kt 抽出，与渲染分文件）：来源档枚举与关键词 × 来源的纯过滤。
 *
 * 全是纯函数、不读盘不写 marker，桌面单测可直接钉死；渲染与回调在 ModManageUi.kt。
 */

/**
 * 已装列表的来源筛选档（Lane modsearch）：[ALL] 不筛，其余一一对应 [ModSource]。
 *
 * 只做**视图过滤**：不读盘、不写 marker、不参与装配裁决；列表行怎么画全看这个档位。
 */
internal enum class ModManageSourceFilter {
    ALL,
    BUILTIN,
    DATA_PACKAGE,
    IMPORTED,
}


/** 来源筛选档是否放行某条来源（[ModManageSourceFilter.ALL] 恒放行）。 */
internal fun ModManageSourceFilter.matches(source: ModSource): Boolean = when (this) {
    ModManageSourceFilter.ALL -> true
    ModManageSourceFilter.BUILTIN -> source == ModSource.BUILTIN
    ModManageSourceFilter.DATA_PACKAGE -> source == ModSource.DATA_PACKAGE
    ModManageSourceFilter.IMPORTED -> source == ModSource.IMPORTED
}


/**
 * 已装列表的纯视图过滤（Lane modsearch）：关键词 × 来源档，保扫描序、不重排。
 *
 * 关键词按 `displayName` / `packageId` / `author` 做**大小写不敏感包含**匹配；只含空白的
 * 查询等同空串（= 全部），免得玩家多敲一个空格就得到空列表。筛选只看来源，**不看启停态**
 * —— 停用的 Mod 照常留在结果里（要藏它只能靠来源档，不是靠搜索框）。
 */
internal fun filterInstalledMods(
    mods: List<InstalledMod>,
    query: String,
    sourceFilter: ModManageSourceFilter,
): List<InstalledMod> {
    val needle = query.trim()
    return mods.filter { mod ->
        sourceFilter.matches(mod.source) && (
            needle.isEmpty() ||
                mod.displayName.contains(needle, ignoreCase = true) ||
                mod.packageId.contains(needle, ignoreCase = true) ||
                mod.author.contains(needle, ignoreCase = true)
            )
    }
}
