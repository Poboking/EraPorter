package com.eratw.port.android

import com.eratw.port.modfamily.FamilyDeclarations
import com.eratw.port.modlivingworld.CharacterDeclarations
import com.eratw.port.modlivingworld.EventDeclarations
import com.eratw.port.modlivingworld.MemoryDeclarations as LwMemoryDeclarations
import com.eratw.port.modlivingworld.RelationshipDeclarations
import com.eratw.port.modmemory.MemoryDeclarations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RT2-B② Kotlin mod **载体注册表**（`ModCarrierRegistry`）的定向钉。
 *
 * 三层：① 注册表行为（名单、packageId 一致性、逐会话新实例）；② GameHost 接线钉
 * （惰性取：总闸关不碰注册表——「关态一个对象都不建」的 B1 判据延伸到载体实例）；
 * ③ ModRuntimeAssembly KDoc 收账钉（「生产为空表」的旧口径不许复活）。
 * 源码钉口径照 `BusyIndicatorWiringTest`。
 */
class ModCarrierRegistryTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $name（试了 ${candidates.joinToString { it.path }}）")
        return file.readText()
    }

    /**
     * 无停用标记的游戏根：目录不存在 ⇒ [ModEnablement.disabledPackageIds] 空集 ⇒
     * providers 走「全量」分支，与批2-3 之前的读数逐项一致。
     */
    private fun gameRootWithoutMarkers(): File =
        File(System.getProperty("java.io.tmpdir"), "eratw-modcarrier-${System.nanoTime()}")

    // ---- 注册表行为 ----

    @Test
    fun `名单非空且 packageId 与载体声明常量一致`() {
        // 本档不装配内置 Kotlin 载体（ModCarrierRegistry.carriers 空表）⇒ 产品口径 skip，断言不动。
        ModSamplesGate.assumeCarriersInstalled()
        val providers = ModCarrierRegistry.providers(gameRootWithoutMarkers())
        assertTrue("注册表不许是空表（空表 = B② 等于没落）", providers.isNotEmpty())
        for ((packageId, mod) in providers) {
            assertTrue("packageId 不许空白：$packageId", packageId.isNotBlank())
            assertTrue("载体实例不许为 null（Pair 第二位）", mod != null)
        }
        assertTrue(
            "eratw.family 载体必须在册（:mod-family 的 F1 载体是第一个登记项）",
            providers.any { it.first == FamilyDeclarations.PACKAGE_ID },
        )
        assertTrue(
            "eratw.memory 载体必须在册（:mod-memory 的 M9-1 记忆 Mod 参考实现）",
            providers.any { it.first == MemoryDeclarations.PACKAGE_ID },
        )
        // M10-1：Living World Demo 四载体（eratw.lw.*，全部定义在 :mod-livingworld 一个模块内）。
        assertTrue(
            "eratw.lw.character 载体必须在册（:mod-livingworld 的角色 Mod）",
            providers.any { it.first == CharacterDeclarations.PACKAGE_ID },
        )
        assertTrue(
            "eratw.lw.relationship 载体必须在册（:mod-livingworld 的关系 Mod）",
            providers.any { it.first == RelationshipDeclarations.PACKAGE_ID },
        )
        assertTrue(
            "eratw.lw.memory 载体必须在册（:mod-livingworld 的 Living World 记忆 Mod）",
            providers.any { it.first == LwMemoryDeclarations.PACKAGE_ID },
        )
        assertTrue(
            "eratw.lw.event 载体必须在册（:mod-livingworld 的社交事件 Mod）",
            providers.any { it.first == EventDeclarations.PACKAGE_ID },
        )
    }

    @Test
    fun `逐次调用取新实例 EraMod 不跨会话共享`() {
        val root = gameRootWithoutMarkers()
        val a = ModCarrierRegistry.providers(root)
        val b = ModCarrierRegistry.providers(root)
        assertEquals("名单内容逐项一致（静态点名，不是探测）", a.map { it.first }, b.map { it.first })
        for (i in a.indices) {
            assertNotSame("载体实例必须逐会话新建：${a[i].first}", a[i].second, b[i].second)
        }
    }

    @Test
    fun `停用标记生效 该载体连实例都不建`() {
        // 本档不装配内置 Kotlin 载体（ModCarrierRegistry.carriers 空表）⇒ 产品口径 skip，断言不动。
        ModSamplesGate.assumeCarriersInstalled()
        val root = File(System.getProperty("java.io.tmpdir"), "eratw-modcarrier-off-${System.nanoTime()}")
        val rt2Dir = ModEnablement.rt2Dir(root)
        try {
            assertTrue(
                "写停用标记必须成功（目录由 setEnabled 自建）",
                ModEnablement.setEnabled(rt2Dir, FamilyDeclarations.PACKAGE_ID, enabled = false),
            )
            val disabled = ModCarrierRegistry.providers(root).map { it.first }
            assertTrue(
                "被停用的载体不许出现在 providers 里：$disabled",
                FamilyDeclarations.PACKAGE_ID !in disabled,
            )
            assertTrue("其余载体必须不受影响", disabled.isNotEmpty())

            assertTrue(
                "删标记必须成功",
                ModEnablement.setEnabled(rt2Dir, FamilyDeclarations.PACKAGE_ID, enabled = true),
            )
            assertTrue(
                "恢复启用后载体必须回到名单",
                FamilyDeclarations.PACKAGE_ID in ModCarrierRegistry.providers(root).map { it.first },
            )
        } finally {
            rt2Dir.deleteRecursively()
        }
    }

    // ---- GameHost 接线钉 ----

    @Test
    fun `装配点惰性取注册表 总闸关不建载体对象`() {
        val host = sourceOf("GameHost.kt")
        assertTrue(
            "attach 调用点必须经单参注册表取载体，且用 if (modActive) 惰性守门" +
                "（关态一个对象都不建的 B1 判据延伸到载体实例）",
            host.contains("modProviders = if (modActive) ModCarrierRegistry.providers(gameRoot) else emptyList()"),
        )
        assertTrue(
            "唯一 DEX 链（P0-1）：宿主类不许再持有第二路代码载体字段与取件缝",
            !host.contains("modCodeCarriers") && !host.contains("carriersFor("),
        )
    }

    @Test
    fun `代码包供给只剩唯一 S5 链 壳层只转交一条缝`() {
        val main = sourceOf("MainActivity.kt")
        assertTrue(
            "唯一 DEX 供给面是 androidDexCarrierProvision（壳层 UI 线程一次注入）",
            main.contains("dexCarriers = androidDexCarrierProvision(this)"),
        )
        assertTrue(
            "旧 S6b 路必须消失：宿主字段 / forGate / ModCodeCarrierSource 一个都不许留在生产装配点" +
                "（两路读同一开关、扫同一目录 ⇒ 撞 ModHostReinstall 重复包硬校验炸整局）",
            !main.contains("host.modCodeCarriers") &&
                !main.contains("ModCodeCarrierProvider.forGate(") &&
                !main.contains("ModCodeCarrierSource {"),
        )
        val registry = sourceOf("ModCarrierRegistry.kt")
        assertTrue(
            "注册表不再提供双参重载与代码载体缝（唯一 DEX 链归 ModDexCarrierSource）",
            !registry.contains("codeCarriersOf") && !registry.contains("ModCodeCarrierSource"),
        )
    }

    @Test
    fun `注册表不许自己摸总闸或偏好（读数单路纪律）`() {
        val registry = sourceOf("ModCarrierRegistry.kt")
        assertTrue(
            "注册表是纯点名表，不许读 UiPrefs（总闸读点只有 MainActivity 一处，B① 口径）",
            !registry.contains("UiPrefs."),
        )
    }

    // ---- 旧口径收账钉 ----

    @Test
    fun `装配文件不许再写 生产为空表 的旧口径`() {
        val assembly = ModRuntimeSplitSourceFixtures.merged(::sourceOf)
        assertTrue(
            "B② 已接线，ModRuntimeAssembly 的 KDoc 不许再写「本波生产为空表 / 供应商注册属需组长接线」",
            !assembly.contains("本波为空表") && !assembly.contains("供应商注册属需组长接线"),
        )
    }
}
