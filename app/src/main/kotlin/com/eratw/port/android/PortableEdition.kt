package com.eratw.port.android

/**
 * EraPorter 一次性移植版的裁剪总闸。
 *
 * 本仓是 eratw-pocket 的冻结 fork，只服务「批量把第三方 era 游戏原版语料编译成
 * 安卓 APK」这一种形态。eraTW 专属与长期运营向的功能全部在这里统一关掉：
 * Mod 导入/管理、素材（背景图/BGM）导入、自动更新、市场、匿名统计、竖屏/混合 overlay。
 *
 * 一次性项目：不做功能开关矩阵，只此一个常量。需要恢复原版完整壳行为时把它改回 false。
 */
internal object PortableEdition {
    /** true = EraPorter 移植版；false = 原 eratw-pocket 完整壳。 */
    const val ENABLED: Boolean = true
}
