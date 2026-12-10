package com.eratw.port.android

import java.io.File
import org.junit.Assume.assumeTrue

/**
 * 内置 Kotlin 载体（`@ModCarrier` 声明 object）**在册与否**的测试闸（2026-12-08 引擎同步后）。
 *
 * ## 为什么需要这道闸
 *
 * EraPorter 是「一次性批量移植」的裁剪档：打包的是第三方 era 语料，**不装配任何内置 Kotlin
 * 载体**——[ModCarrierRegistry] 的 carriers 是写定的空表（见其 KDoc），而 [PortableEdition]
 * 又把整个 Mod 面关掉（`ENABLED = true` ⇒ 生产 `modActive` 恒 false）。凡以「生产注册表里有
 * family / memory / livingworld 载体」为前提的用例，在这一档**整条前提不成立**：不是断言写错，
 * 也不是功能坏了，是产品口径不同。
 *
 * 处理方式按 JUnit 的正规手法：`assumeTrue`（报告里是 **skipped**，既不算通过也不算失败），
 * **断言一条都不改**——载体装配恢复的那天这些用例自动重新执行，判据原样生效。
 *
 * ## 判据来源
 *
 * 只读 [ModCarrierRegistry] 的公开读面 [ModCarrierRegistry.providers]（`carriers` 的投影），
 * 不读偏好、不碰总闸、不 newMod() 之外的东西：册上有载体 ⇒ 名单非空。
 */
internal object ModSamplesGate {

    /** 生产注册表当前在册的 packageId 名单（无停用标记的游戏根 ⇒ 走全量分支）。 */
    fun carrierPackageIds(): List<String> =
        ModCarrierRegistry.providers(
            File(System.getProperty("java.io.tmpdir"), "mod-samples-gate-${System.nanoTime()}"),
        ).map { it.first }

    /**
     * 本档没有内置载体 ⇒ 跳过当前用例（产品口径 skip，报告计入 skipped）。
     *
     * 消息里带出在册名单读数：恢复装配后这条 assumption 自然成立，用例重新跑起来。
     */
    fun assumeCarriersInstalled() {
        val ids = carrierPackageIds()
        assumeTrue(
            "本档不装配内置 Kotlin 载体（EraPorter 打第三方语料：ModCarrierRegistry.carriers 是空表，" +
                "且 PortableEdition.ENABLED=${PortableEdition.ENABLED} 让生产 modActive 恒 false）" +
                "⇒ 以生产注册表为前提的用例按产品口径跳过；载体重新装配后自动恢复执行。在册=$ids",
            ids.isNotEmpty(),
        )
    }
}
