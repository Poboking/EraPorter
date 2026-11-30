package com.eratw.port.android.market

/**
 * 「全部更新」的纯模型（C3 市场收敛）：三态读数、批量目标、批量汇报与文案。
 *
 * ## 为什么单独一个文件
 *
 * 判定不该长在 Compose 里：三态计数、哪些行该更新、批量跑完怎么定位失败项，都是**纯函数**，
 * JVM 直测；渲染只读结果。装的动作本身仍在宿主（[MarketService.install] 要真下载/落盘），
 * 本文件用注入的 `install` 闭包把它隔离出去，于是「单项失败不中断整批」这条判据能在单测里
 * 用假装直接钉住，不需要联网也不需要仓库。
 *
 * ## 三态口径（与 [MarketService.updateCheck] 同一份真源，不重算）
 *
 * - [MarketUpdateTally.updatable] —— `UpdateCheckState.Updatable`（有更新）；
 * - [MarketUpdateTally.latest] —— `Latest`（已最新）；
 * - [MarketUpdateTally.failed] —— `Failed`（检查失败：版本号读不出等）；
 * - [MarketUpdateTally.ahead] —— `Ahead`（本机比索引新：不算「可更新」，但要上屏，且
 *   与「已最新」分开，避免把「本地更超前」说成「已最新」）；
 * - update 表里为 null 的行 = 本机没装过（「没装」不是态，是另一个动作 INSTALL），**不进任何计数**。
 */
data class MarketUpdateTally(
    val updatable: Int = 0,
    val latest: Int = 0,
    val failed: Int = 0,
    val ahead: Int = 0,
) {
    /** 三态（更新面）总行数：0 = 市场里没有任何装过的包，抬头那行不出现。 */
    val checked: Int get() = updatable + latest + failed + ahead

    /** 有没有可更新项（按钮是否该亮）。 */
    val hasUpdatable: Boolean get() = updatable > 0
}

/** 批量更新里的一行目标：键用于定位（`kind/id@version`），名称与版本用于上屏。 */
data class MarketUpdateTarget(
    val key: String,
    val name: String,
    val version: String,
) {
    fun toFailure(reason: String): MarketUpdateFailure = MarketUpdateFailure(key, name, version, reason)
}

/** 批量更新的一项失败（可定位：名称 + 版本 + 原因，键用于回查行）。 */
data class MarketUpdateFailure(
    val key: String,
    val name: String,
    val version: String,
    val reason: String,
)

/**
 * 一次批量更新的汇报。
 *
 * `attempted` 与 `done + failures.size` 必须相等（有单测钉住）——差一条就说明有项被静默吞了，
 * 那正是「中途单项失败」最容易漏掉的形态。
 */
data class MarketUpdateReport(
    val attempted: Int,
    val done: Int,
    val failures: List<MarketUpdateFailure>,
)

object MarketUpdateBatch {

    /** 三态计数：只读 update 表（服务算好的那份），null = 没装，不进任何计数。 */
    fun tally(updates: Map<String, UpdateCheckState?>): MarketUpdateTally =
        updates.values.fold(MarketUpdateTally()) { acc, state ->
            when (state) {
                null -> acc
                is UpdateCheckState.Updatable -> acc.copy(updatable = acc.updatable + 1)
                is UpdateCheckState.Latest -> acc.copy(latest = acc.latest + 1)
                is UpdateCheckState.Failed -> acc.copy(failed = acc.failed + 1)
                is UpdateCheckState.Ahead -> acc.copy(ahead = acc.ahead + 1)
            }
        }

    /** 批量目标 = 动作是 UPDATE 的那些行（顺序照名单原序，不重排）。 */
    fun targets(groups: List<MarketViewModel.MarketGroup>): List<MarketUpdateTarget> =
        groups.asSequence()
            .flatMap { it.rows.asSequence() }
            .filter { it.action == MarketViewModel.MarketRowAction.UPDATE }
            .map { row ->
                MarketUpdateTarget(
                    key = MarketViewModel.indexRowKey(row.entry),
                    name = row.entry.name,
                    version = row.entry.version,
                )
            }
            .toList()

    /**
     * 顺序跑完一批：**单项失败不中断**，异常也折成该项失败（不吞、不整批放弃）。
     *
     * @param install 单项安装：返回 null = 成功；返回原因串 = 该项失败（宿主把
     *   `InstallOutcome` 的三态折成一句人话再交进来）。抛异常同样记为该项失败，原因取
     *   异常消息（空则类名），**继续下一项**。
     */
    fun run(
        targets: List<MarketUpdateTarget>,
        install: (MarketUpdateTarget) -> String?,
    ): MarketUpdateReport {
        val failures = ArrayList<MarketUpdateFailure>()
        var done = 0
        for (target in targets) {
            val reason = runCatching { install(target) }.getOrElse { error ->
                error.message?.takeIf { it.isNotBlank() }
                    ?: error::class.simpleName
                    ?: "未预期异常"
            }
            if (reason == null) {
                done += 1
            } else {
                failures += target.toFailure(reason)
            }
        }
        return MarketUpdateReport(attempted = targets.size, done = done, failures = failures)
    }
}
