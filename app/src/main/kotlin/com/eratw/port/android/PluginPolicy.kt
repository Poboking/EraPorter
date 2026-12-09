package com.eratw.port.android

/**
 * app 侧的补丁/插件策略**只读视图**（PLUGIN-POLICY）。
 *
 * ## 2026-12-08 引擎同步后的分工
 *
 * Kotera 侧把「哪些 ERB 补丁被整体禁载」从引擎代码里搬到了**编译期清单**：
 * `specs/erb-disable.list` + erbcc 的 `--erb-disable` / `-PeratwErbDisable`。
 * 原先的 `DisabledErbPatchCatalog` 与 `ErbPatchPolicy.Entry` 已从引擎 API 移除，
 * 禁载只发生在出包时（命中脚本零切片、标签留空体），**运行期 app 不知道也不需要知道**。
 *
 * ## 为什么本档是空表
 *
 * EraPorter 是「一次性批量移植」的裁剪档：打包的是**第三方 era 语料**（foreign corpus），
 * eraTW 自身的 AI 对话补丁（`ai-chat`）根本不在这批语料里，旧目录对出包结果零影响。
 * 因此这里保留一个空的只读目录，仅为设置页卡片与既有调用点维持稳定名字；
 * 真需要禁载某个脚本时，走编译期清单（`ports/<id>/compat.yaml` 或 `-PeratwErbDisable`），
 * 不要在这里加运行期开关（本档不落盘、不开开关）。
 */
object PluginPolicyCatalog {

    /** 目录条目：只保留上屏需要的稳定 id。 */
    data class Entry(val id: String)

    /**
     * 全目录（本档为空；顺序即设置页列出序）。
     *
     * 空表是**有意的**：见类 KDoc——禁载已改为编译期清单，运行期不再有可列条目。
     */
    val all: List<Entry> = emptyList()

    /**
     * 目录内条目的设置页展示名（id → [PluginPolicyCopy] 文案键）。**未映射直接炸** ——
     * 目录新增条目漏加三语文案键属于验收红（AGENTS.md §6），不让裸 id 上屏冒充文案。
     */
    fun displayName(id: String, copy: PluginPolicyCopy): String = copy.nameFor(id)
}
