package com.eratw.port.android.market

import com.eratw.port.core.patch.ModuleDescriptor

/**
 * `pack.json` 的 `requires` 形状闸（C2 依赖声明；本应用扩展，市场契约无此字段）。
 *
 * 独立成文件与 [parseDeclaredOverrides] 同一条理由：它是清单解析里唯一与骨架无关的纯 JSON
 * 形状判据，挂在 [MarketVerifierImpl] 里只会把「加一个字段 = 挪一个方法」变成常态。
 *
 * **语法权威与模块层同一处**：每条都必须通过 [ModuleDescriptor.parseRequiresConstraint]
 * （`<pkgId>` 或 `<pkgId>@[<min>,<max>]`，双闭区间），不在这里另造版本语法——市场层只做形状，
 * 存在性与版本区间裁决在导入装前体检与装配期 `ModuleLinkOrder`（同一份解析）。
 *
 * 返回 (声明, 问题)，两选一永远非空：缺席 / 显式 null 都 = 无依赖（空表，不区分）；
 * 空数组 = 显式「不依赖任何包」，同样回空表（与 overrideFunctions 的 [] 语义差别在此：
 * 空依赖没有额外含义，不需要区分 null 与 []）。
 */
internal fun parseDeclaredRequires(obj: JsonObject): Pair<List<String>, String?> =
    when (val node = obj.opt("requires")) {
        null, is JsonNull -> emptyList<String>() to null
        !is JsonArray -> emptyList<String>() to "requires 必须是字符串数组（缺省 = 无依赖）"
        else -> {
            val badShape = node.items.indexOfFirst { item ->
                val value = (item as? JsonString)?.value
                value == null || value.isBlank() || value.length > MAX_REQUIRE_LENGTH
            }
            if (badShape >= 0) {
                emptyList<String>() to "requires[$badShape] 必须是包名字符串（非空且 ≤ $MAX_REQUIRE_LENGTH 字符）"
            } else {
                val entries = node.items.map { (it as JsonString).value }
                val badSyntax = entries.indexOfFirst { entry ->
                    runCatching { ModuleDescriptor.parseRequiresConstraint(entry) }.isFailure
                }
                if (badSyntax >= 0) {
                    emptyList<String>() to
                        "requires[$badSyntax] 语法非法：${entries[badSyntax]}（形如 pkg 或 pkg@[1.0,2.0]）"
                } else {
                    entries to null
                }
            }
        }
    }

/** 单条依赖条目长度上限（`<pkgId>@[<min>,<max>]` 远小于它；超长只可能是坏档）。 */
private const val MAX_REQUIRE_LENGTH = 128
