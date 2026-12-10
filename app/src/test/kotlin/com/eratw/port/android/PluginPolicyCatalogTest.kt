package com.eratw.port.android

import com.eratw.port.core.policy.ErbDisablePlan
import com.eratw.port.core.policy.ErbPatchPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 补丁策略目录（PLUGIN-POLICY，2026-11-07；2026-12-08 引擎同步后改口径）的接线钉。
 *
 * ## 2026-12-08 之后的分工（本钉的判据面跟着搬了一次）
 *
 * Kotera 把「哪些 ERB 补丁被整体禁载」从**引擎数据**（已移除的 `DisabledErbPatchCatalog`）
 * 搬到了**编译期清单**：`specs/erb-disable.list` + `specs/erb-disable-permanent.list`
 * （经 [ErbDisablePlan] 合成规则表）+ erbcc 的 `--erb-disable` / `-PeratwErbDisable`；
 * 判定内核只剩纯机制 [ErbPatchPolicy]（规则表**由调用方传**，内核不认任何具体补丁）。
 * app 侧 [PluginPolicyCatalog] 因此是一张**写定的空表**（见其类 KDoc：本档打 foreign corpus，
 * eraTW 的 ai-chat 补丁不在这批语料里），运行期不再有「策略缺席位」这条 API。
 *
 * 本钉守住四条消费链不断：
 * 1. app 目录在裁剪档为空表，且**禁载规则的唯一来源是编译期**——app 不自带规则、不直连引擎
 *    策略面；空表 ⇒ 零禁载（不是「恰好空」，是写定的空）；
 * 2. app 依赖的**判定语义**没有漂：目录前缀规则命中脚本、ERC 大小写/分隔符归一、
 *    `.ERH` 变量头保留（主语料静态引用，删了全量编译判红）、目录边界不误伤同名前缀、
 *    目录外不误伤。逐字节的「真编译两遍对拍」在 erbcc 的 `ErbPatchExclusionTest`，不在本面冒充；
 * 3. [GameHost.wireCorpusNativeMethods] 与装载趟裁决（prefillSharpLinks）的**三段序不动**，
 *    且装配位不得回炉已移除的运行期缺席位 API；
 * 4. 设置页 Mod 档「补丁兼容性」卡遍历全目录、取域文案表 [PluginPolicyCopy] 的三语文案全档齐备，
 *    id→展示名**未映射直接炸**（不让裸 id 上屏）。
 *
 * 源码哨兵手法与 [GameHostSharpWireTest] 同族（app 单测面无 Robolectric，实例化不了
 * GameHost/Compose，代码形状骗不了 grep）。
 */
class PluginPolicyCatalogTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $name（试了 ${candidates.joinToString { it.path }}）")
        return file.readText(Charsets.UTF_8)
    }

    /**
     * 4.981 语料里 AI 对话补丁的目录规则（`ERB/DLC/AI对话补丁/对话调用.erb:35-36`）。
     *
     * 这一天由账本 `enabled: false` 投影 / `specs/erb-disable.list` 提供，**不在 app 侧**；
     * 本钉只借它验证「app 依赖的判定口径」没漂，不代表 app 拥有一份规则表。
     */
    private val aiChatRule = "DLC/AI对话补丁/"

    // -----------------------------------------------------------------
    // 1. 目录与规则来源
    // -----------------------------------------------------------------

    @Test
    fun `目录在裁剪档为空表 禁载规则只认编译期清单`() {
        assertEquals(
            "本档目录必须为空表（EraPorter 打的是第三方 foreign corpus，eraTW 的 ai-chat 不在这批语料里）",
            emptyList<PluginPolicyCatalog.Entry>(),
            PluginPolicyCatalog.all,
        )
        assertTrue(
            "空表是写定的，不是「运行时算出来恰好空」——不许在 app 侧按语料探测生成条目",
            PluginPolicyCatalog.all.none { it.id.isNotBlank() },
        )
        // 规则表两个来源（账本派生 / 追加清单）都为空 ⇒ 零禁载：禁载的唯一入口在出包期。
        assertTrue("零禁载计划必须是空表", ErbDisablePlan.EMPTY.isEmpty())
        assertFalse(
            "app 不带任何规则时一个脚本都不禁（禁载不能从 app 侧偷偷发生）",
            ErbPatchPolicy.isExcluded("DLC/AI对话补丁/对话调用.erb", ErbDisablePlan.EMPTY.allRules),
        )
    }

    @Test
    fun `app 目录只是只读视图 不许长回第二份目录或第二份规则表`() {
        val src = sourceOf("PluginPolicy.kt")
        assertTrue(
            "目录条目必须只保留上屏需要的稳定 id（nativeMethodNames / erbPathPrefixes 已随引擎重构移除）",
            src.contains("data class Entry(val id: String)"),
        )
        assertTrue(
            "目录必须是写定的空表字面量（本档不装配任何可列条目）",
            src.contains("val all: List<Entry> = emptyList()"),
        )
        assertFalse(
            "不许把运行期缺席位的字段长回来：absentNativeMethodNames / markPolicyAbsent 那条链已移除",
            src.contains("nativeMethodNames"),
        )
        assertFalse(
            "不许把目录路径规则长回来：禁载规则只认编译期清单，app 侧不许持有第二张表",
            src.contains("erbPathPrefixes"),
        )
        assertFalse(
            "app 不许直连引擎策略面另造一份判定（唯一真源在账本 / specs 清单，经 erbcc 编译期生效）",
            src.contains("com.eratw.port.core.policy"),
        )
        assertFalse(
            "本档不开运行期开关、不落盘（见 PluginPolicy.kt KDoc 末段）",
            src.contains("SharedPreferences"),
        )
    }

    // -----------------------------------------------------------------
    // 2. 判定语义（app 依赖的引擎口径）
    // -----------------------------------------------------------------

    @Test
    fun `引擎判定语义未漂 目录边界与 ERH 例外照旧`() {
        val rules = listOf(aiChatRule)
        assertTrue(
            "目录前缀规则必须命中补丁脚本（整体禁载的作用面）",
            ErbPatchPolicy.isExcluded("DLC/AI对话补丁/对话调用.erb", rules),
        )
        assertTrue(
            "分隔符与大小写归一后仍须命中（语料里 .erb/.ERB 混用）",
            ErbPatchPolicy.isExcluded("DLC\\AI对话补丁\\对话调用.ERB", rules),
        )
        assertEquals(
            "命中时回报的 owner 就是规则原文（留痕用，不能是归一后的形态）",
            aiChatRule,
            ErbPatchPolicy.ownerOf("DLC/AI对话补丁/对话调用.erb", rules),
        )
        assertFalse(
            "ERH 变量头必须保留（主语料 5 处静态引用，删了全量编译判红）",
            ErbPatchPolicy.isExcluded("DLC/AI对话补丁/AI返回参数.ERH", rules),
        )
        assertFalse(
            "目录边界不得误伤同名前缀的其它目录",
            ErbPatchPolicy.isExcluded("DLC/AI对话补丁2/别的.ERB", rules),
        )
        assertFalse(
            "目录外脚本不得被误禁",
            ErbPatchPolicy.isExcluded("SHOP関連/OPTION_COM_FILTER.ERB", rules),
        )
    }

    // -----------------------------------------------------------------
    // 3. 装配序
    // -----------------------------------------------------------------

    @Test
    fun `GameHost 消费全目录打缺席位 且先于装载趟裁决`() {
        val src = sourceOf("GameHost.kt")
        val wireAt = src.indexOf("wireCorpusNativeMethods(fresh)")
        val prefillAt = src.indexOf("prefillSharpLinks(fresh.store.aux")
        assertTrue("装配段必须有 wireCorpusNativeMethods(fresh)（三段序第一段）", wireAt >= 0)
        assertTrue("装配段必须有 prefillSharpLinks(fresh.store.aux …)（三段序第二段）", prefillAt >= 0)
        assertTrue(
            "缺席位必须在装载趟裁决之前定型（wire 调用点先于 prefillSharpLinks 扫描）",
            wireAt < prefillAt,
        )
        // 函数声明在文件前部、调用点在装配段（文件尾部），源码 index 顺序不代表执行序：
        // 这里改为切出 wireCorpusNativeMethods 的函数体单独验「消费全目录 + 打缺席位」。
        val declAt = src.indexOf("private fun wireCorpusNativeMethods(")
        assertTrue("GameHost 必须声明 wireCorpusNativeMethods", declAt >= 0)
        val nextKDoc = src.indexOf("\n    /**", declAt)
        val body = src.substring(declAt, if (nextKDoc > declAt) nextKDoc else src.length)
        // 2026-12-08 引擎同步：运行期「策略缺席位」已移除（ERB 整体禁载改成编译期一次性生效，
        // specs/erb-disable.list + erbcc --erb-disable）。装配位只剩一条可观测日志，判据随之转向。
        assertFalse(
            "装配位不得再调已移除的运行期缺席位 API（absentNativeMethodNames）",
            body.contains("ErbPatchPolicy.absentNativeMethodNames()"),
        )
        assertFalse(
            "装配位不得再调已移除的 registry.markPolicyAbsent",
            body.contains("registry.markPolicyAbsent("),
        )
        assertTrue(
            "装配位仍应把本地方法表打进可观测日志（registry.names()）",
            body.contains("registry.names()"),
        )
        assertTrue(
            "装配位不得回炉造桩（本版不往注册表放任何名字）",
            !body.contains("registry.register("),
        )
    }

    // -----------------------------------------------------------------
    // 4. 设置页卡片
    // -----------------------------------------------------------------

    @Test
    fun `设置页卡片遍历全目录 且三语展示名全档齐备`() {
        val src = sourceOf("SettingsActivity.kt")
        assertTrue("Mod 档必须有补丁兼容性卡（PluginPolicyCard）", src.contains("PluginPolicyCard(text = text)"))
        assertTrue("卡片必须遍历全目录（PluginPolicyCatalog.all.forEach）", src.contains("PluginPolicyCatalog.all.forEach"))
        assertTrue(
            "卡片必须按设置页语言取域文案表（PluginPolicyCopy.of(text.lang)）",
            src.contains("PluginPolicyCopy.of(text.lang)"),
        )
        for (lang in SettingsLanguage.entries) {
            val copy = PluginPolicyCopy.of(lang)
            assertEquals("$lang 档语言位必须与查询一致", lang, copy.lang)
            PluginPolicyCatalog.all.forEach { plugin ->
                val name = PluginPolicyCatalog.displayName(plugin.id, copy)
                assertTrue("$lang 档 ${plugin.id} 展示名为空", name.isNotBlank())
                assertTrue("$lang 档 ${plugin.id} 展示名不得回退裸 id", name != plugin.id)
            }
            assertTrue("$lang 档禁用状态文案为空", copy.disabled.isNotBlank())
            assertTrue("$lang 档卡片标题为空", copy.title.isNotBlank())
            assertTrue("$lang 档卡片说明为空", copy.intro.isNotBlank())
            assertTrue(
                "$lang 档 AI 对话补丁展示名必须留档（将来重新引入可列条目时直接复用，别再补一遍三语）",
                copy.aiChatName.isNotBlank() && copy.aiChatName != "ai-chat",
            )
            // 目录为空时这条映射面必须仍然 fail-closed：未映射 id 不许裸上屏冒充文案。
            val unmapped = "__unmapped_plugin__"
            try {
                val leaked = PluginPolicyCatalog.displayName(unmapped, copy)
                fail("$lang 档未映射 id 必须直接炸，实际返回了 \"$leaked\"")
            } catch (e: IllegalStateException) {
                assertTrue(
                    "$lang 档 fail-closed 的报错必须点出那个 id（否则漏档查不出来）：${e.message}",
                    e.message.orEmpty().contains(unmapped),
                )
            }
        }
    }
}
