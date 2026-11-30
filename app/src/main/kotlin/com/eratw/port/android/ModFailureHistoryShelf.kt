package com.eratw.port.android

import androidx.compose.runtime.mutableStateOf

/**
 * B5 失败台账回看的**只读显示架**（UI 壳层的展示态，不是领域状态）。
 *
 * 为什么需要它：`SettingsScreen` 的参数表已贴 detekt `LongParameterList` 阈值（存量违例），
 * 再为一张卡加形参会把声明行变成 diff 触达行、给本 lane 添一条增量违例；而回看数据只有
 * 导入卡一处消费。故照仓内 `ModImportSessionChannel` 的「装卸式通道」形态做一个极薄的
 * 展示架：Activity 装配/刷新时 [publish]，卡片 [read]。
 *
 * 与 `ModImportSessionChannel` 的差别：那一个是 `@Volatile` 取活引用（非 Compose 态），
 * 本架用 `mutableStateOf` —— 历史是**一份不可变列表**，需要 Composable 读到变化就重组。
 *
 * 纯展示态纪律：这里不写盘、不判导入语义；数据唯一来源 = `ModFailureRecorder.recent(N)`。
 */
internal object ModFailureHistoryShelf {

    private val shelf = mutableStateOf<List<ModFailureEntry>>(emptyList())

    /** 发布最新历史（Activity 装配/刷新时调；主线程）。 */
    fun publish(entries: List<ModFailureEntry>) {
        shelf.value = entries
    }

    /** 当前读数（Composable 读它即订阅重组）。 */
    val current: List<ModFailureEntry>
        get() = shelf.value
}
