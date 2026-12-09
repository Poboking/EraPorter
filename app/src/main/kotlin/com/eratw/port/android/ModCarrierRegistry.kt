package com.eratw.port.android

import com.eratw.port.modapi.EraMod
import java.io.File

/**
 * RT2 Kotlin mod **载体注册表**（K4-min 的 build-time mod registry，RT2-B② 接线）。
 *
 * ## 它是什么
 *
 * 把「编译进 APK 的 Kotlin mod 载体」交给装配侧的一张表：唯一生产来源，[attach] 开态经它取
 * `modProviders` 名单（`GameHost` 调用点 `if (modRuntime)` **惰性取**——总闸关时不碰本表，
 * 「关态一个对象都不建」的 B1 判据延伸到载体实例）。
 *
 * ## 名单从哪来（2026-11-16 起）
 *
 * 来自 `:mod-registry` 生成的 `ModRegistry.carriers`：构建期扫各 `mod-*` 模块 main 源集里
 * 打了 `@ModCarrier` 的声明 object。**本文件不再点名任何载体**，也不搞 classpath 扫描或
 * ServiceLoader —— 注解在**构建期**被展开成一张静态表，运行期仍是普通对象引用，零反射。
 *
 * 为什么换掉「显式登记一行」：这条登记义务原先要在**两处**各履行一次（这里是设备侧装配，
 * `tools/modgen` 的 `BuiltinManifestBuild.carriers` 是资产侧），漏一处不报错、不失败，只是
 * 那个 mod **静默不生效**。现在两边都读 `ModRegistry.carriers`，登记面只剩声明 object 自身。
 *
 * ## 登记规则
 *
 * - 载体在自己的声明 object 上打 `@ModCarrier` 并实现 `ModCarrierDeclaration`（给出
 *   `packageId` / `manifest` / `newMod()`），即自动在册；漏实现是**编译错误**，不是静默失效。
 * - [providers] 每次**逐会话取新实例**（[EraMod] 不跨会话共享状态；声明是无状态的，
 *   实例仍不复用，装进去的 Registration 全挂当次会话）。
 * - packageId 必须与该载体的磁盘 manifest（mods 目录 rt2 子树下的点 manifest 文件）声明一致：不在快照内 =
 *   `ModRuntimeHost.install` 逐 mod fail-closed（`active=false` 上日志面），不整链炸、
 *   不静默跳过——所以「登记了载体但没装 manifest」的显性症状是日志里一条
 *   `mod.install pkg=… active=false`，不是崩溃。
 * - 顺序由 `ModRegistry` 按 packageId 升序给出（与构建期目录扫描顺序无关，逐位确定）。
 */
object ModCarrierRegistry {

    /**
     * 编译进 APK 的 Kotlin mod 载体名单。
     *
     * ## 2026-12-08 引擎同步后的空表
     *
     * `ModRegistry.carriers` 原先由 Kotera 的 `:mod-registry` 工程构建期扫描 `@ModCarrier`
     * 生成；那次同步把载体下放成 `:samples:*` 示例、注册表生成迁到上游壳层自有的
     * `:himera-runtime`，Kotera 不再导出 `com.eratw.port.modapi.registry.ModRegistry`。
     *
     * EraPorter 是裁剪档：打包的是第三方 era 语料，**不装配任何内置 Kotlin 载体**
     * （旧注册表在旧 pin 下只列出 Kotera 侧样例模块）。因此这里返回空表即可，
     * 调用方语义不变（空表 ⇒ `modProviders` 为空 ⇒ 不装任何内置载体）。
     */
    private val carriers: List<Carrier> = emptyList()

    /** 载体声明的最小投影（packageId + apiVersion + 实例工厂）。 */
    private class Carrier(val packageId: String, val apiVersion: Int, val newMod: () -> EraMod)

    /**
     * 编译进 APK 的 Kotlin mod 载体名单（顺序 = 按 packageId 升序的 install 序）。
     *
     * [gameRoot] 只为读 `mods/rt2/` 的停用标记（[ModEnablement]）：被玩家关掉的载体连实例
     * 都不建，与数据包侧「manifest + `.erbm` 一起摘掉」同一语义（批2-3）。
     */
    fun providers(gameRoot: File): List<Pair<String, EraMod>> {
        val disabled = ModEnablement.disabledPackageIds(ModEnablement.rt2Dir(gameRoot))
        if (disabled.isEmpty()) {
            return carriers.map { carrier -> carrier.packageId to carrier.newMod() }
        }
        return carriers.mapNotNull { carrier ->
            if (carrier.packageId in disabled) null else carrier.packageId to carrier.newMod()
        }
    }

    /**
     * 单个载体的**新实例**（Lane DZ 回滚态重装的实例来源）。
     *
     * 与 [providers] 同一构造口径（每取一次 `newMod()` 一个新实例、状态不跨调用复用），
     * 只是按 packageId 定取；停用标记（[ModEnablement]）同样先查——玩家关掉的载体不建实例。
     * 不在册 / 已停用 ⇒ null（调用方据此不投递重装请求）。本档空表 ⇒ 恒 null。
     */
    fun providerFor(gameRoot: File, packageId: String): EraMod? {
        val carrier = carriers.firstOrNull { it.packageId == packageId }
        val disabled = packageId in ModEnablement.disabledPackageIds(ModEnablement.rt2Dir(gameRoot))
        return if (carrier == null || disabled) null else carrier.newMod()
    }

    /**
     * 版本读数用的声明表（VS-1）：packageId → 作者声明的 `EraMod.apiVersion`。
     *
     * 只读声明级 `apiVersion`；**绝不**在这里 `newMod()`：设置页在总闸关着时也会读它。
     * 本档空表 ⇒ 恒空。
     */
    fun versionDeclarations(): List<Pair<String, Int>> =
        carriers.map { carrier -> carrier.packageId to carrier.apiVersion }
}
