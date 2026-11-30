package com.eratw.port.android

import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.HeirSelectionBridge
import com.eratw.port.modapi.HeirSelectionCapable
import com.eratw.port.modapi.OuterRoundDomainProvider

/**
 * 宿主侧能力探测（ADR-015 S3 / 铁律 11 的壳层唯一解耦点）。
 *
 * 壳层从此只问「谁有这个能力」，不问「哪个包实现了什么类」：家督继任、嵌套仲裁驱动、外轮域声明
 * 三件事分别走 [HeirSelectionCapable] / [OuterRoundDomainProvider]，于是 app 生产源集对业务 mod
 * 的包 0 import（构建期由 :mod-registry 的 implementation 依赖物理拦着）。
 *
 * 全部函数按 packageId 字典序处理 ⇒ 同一装配得同一结果（不依赖 Map 迭代序）；纯过程、无状态
 * （铁律 4），只在 VM 线程的装配 / 页边界调用。
 */
internal object ModCapabilityProbe {

    /**
     * 本局的家督继任载体：按 packageId 字典序取**首个**实现 [HeirSelectionCapable] 的活跃载体，
     * 返回「包名 + 桥」。
     *
     * 只看 [ModRuntimeSession.activePackages]（装载成功且已启用）⇒ 停用 / 装载失败 / 未装的包
     * 天然被排除；本局一个都没有时返回 null（调用方据此清快照、丢弃请求）。
     */
    fun heirSelectionCarrier(session: ModRuntimeSession): Pair<String, HeirSelectionBridge>? =
        session.activePackages.sorted().firstNotNullOfOrNull { packageId ->
            (session.carrierModOf(packageId) as? HeirSelectionCapable)
                ?.let { capable -> packageId to capable.heirSelectionBridge }
        }

    /**
     * 本局有哪些活跃包支持家督继任（设置页据此决定整块渲染，不再扫盘比对包名）。
     *
     * 顺序 = packageId 字典序，便于日志与断言；空集 = 本局没有继任能力，设置页整块不出现。
     */
    fun heirSelectionPackages(session: ModRuntimeSession): Set<String> =
        session.activePackages.sorted()
            .filter { session.carrierModOf(it) is HeirSelectionCapable }
            .toSet()

    /**
     * 外轮域清单：按 packageId 升序遍历 [providers]，取实现 [OuterRoundDomainProvider] 的载体
     * 声明，**去重保序**拼接。
     *
     * 去重保序的理由：两家声明同一域时外轮只该跑一遍（重复跑 = 同一批候选被裁决两次）；
     * 保序的理由：域的执行顺序会进诊断与 RAND 消耗序列，必须可复现。无载体声明 ⇒ 空表 ⇒
     * 外轮完全旁路。
     */
    fun collectOuterRoundDomains(providers: List<Pair<String, EraMod>>): List<String> {
        val merged = LinkedHashSet<String>()
        for ((_, mod) in providers.sortedBy { it.first }) {
            val provider = mod as? OuterRoundDomainProvider ?: continue
            merged.addAll(provider.outerRoundDomains())
        }
        return merged.toList()
    }
}
