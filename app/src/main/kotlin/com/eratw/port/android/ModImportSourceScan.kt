package com.eratw.port.android

import com.eratw.port.core.compile.ConstantKeywordResolver
import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.data.csv.GameData
import com.eratw.port.core.data.csv.GameDataLoader
import com.eratw.port.core.data.csv.UserKeywordTables
import com.eratw.port.core.expr.OperandType
import com.eratw.port.core.frontend.ErbPreprocessor
import com.eratw.port.core.frontend.sizeConsts
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.loader.ModPatchLoader
import com.eratw.port.core.stmt.SymbolTable
import com.eratw.port.core.vars.DimParseConfig
import com.eratw.port.core.vars.DimParser
import com.eratw.port.platform.storage.ModStore
import java.io.File

// 导入源的预扫与编译期符号表（原 ModImportController.kt 的类内纯函数块）。

/**
 * 首个**可用** `@` 函数头的名字（补丁头 `entry-function` 字段的来源）。
 *
 * B4（2026-11 整包导入实测）：群友整合包排序第一的 M_KOJO_K16_5_IMAGE.ERB 全文件
 * 在 `[SKIPSTART]` 块内——旧实现不认 SKIPSTART，把跳过块里的 @ 名当 entry，
 * I3 校验「入口函数不存在」整包死。本预扫改用 core-vm 的 [ErbPreprocessor]
 * 驱动同一条状态机（PatchCompiler 预扫与 LogicalLineReader 的共用口径，
 * spec: ErbLoader.cs:25-181），与其零漂移：
 *
 *  - `[SKIPSTART]`..`[SKIPEND]` 块内的行不产出函数头。SKIPSTART **不嵌套**：
 *    重复使用原版 Warn level 1 后忽略、不叠栈（spec: ErbLoader.cs:43-60
 *    DuplicateSkipstart）；块内嵌套的 `[IF 宏]` 无法解锁区间——每条指令处理后
 *    无条件 `if (skip) disabled = true`（spec: ErbLoader.cs:163-166 强制位）。
 *  - 未闭合（SKIPSTART 无 SKIPEND）：状态持续到文件尾（原版 fileEnd 只 Warn
 *    level 1 不复位区间，spec: ErbLoader.cs:169-180 + :513 调用点）——本预扫
 *    丢弃告警面，行为等价「余行全禁用」。
 *  - `[SKIPEND]` 无配对：原版 UnexpectedSkipend level 1 忽略、不改状态
 *    （spec: ErbLoader.cs:127-141）。
 *  - `;` 注释行、指令行（`[` 起头整行消费）不可能是函数头。
 *  - 大小写不敏感（`[skipstart]` 同效，kw 按 Locale.ROOT 归一）与前导空白容忍
 *    （content 先 trim 再进状态机，process 的合同）。
 *
 * 判定与 [PatchCompiler] 的函数名口径逐字同源（`@` 之后到首个空白、`(`、`,` 的段）。
 * `entry-function` 在装载期没有运行语义（入口恒为 base 的，铁律），它只是补丁的
 * 定位信息（I7）；预扫取「装载序第一个可用函数头」稳定标识一份补丁。
 *
 * [macroNames] 是 `[IF 宏]` 的判定表：生产调用点（[compilePatch]）传 base 侧车
 * `dimParseConfig.macros` 的宏名集——与 [PatchCompiler] 预扫/编译的宏表**同一张表**
 * （spec: PatchCompiler.kt:971/:979 `metadata.dimParseConfig.macros.keys`，即
 * ErbLoader.cs:94 的 `[IF 宏]` 判定口径），预扫与编译器对同一文件不再有宏启用
 * 分支的判定差（ERA-W4 收口：此前预扫恒按空集跑，`[IF 已定义宏]` 启用分支里的
 * @ 行被预扫判禁用、编译器判启用，取到错位 entry 伤 I7 定位信息）。单测直呼时
 * 缺省空集 = 与收口前行为逐位一致（无宏分支的源零差异）。
 */
internal fun ModImportController.firstFunctionNameOf(
    text: String,
    macroNames: Set<String> = emptySet(),
): String? {
    val preprocessor = ErbPreprocessor(
        debugMode = false,
        macroNames = macroNames,
        file = "ModImportController.firstFunctionNameOf",
    )
    return text.lineSequence().withIndex().firstNotNullOfOrNull { (lineIndex, rawLine) ->
        functionNameAt(preprocessor, lineIndex, rawLine)
    }
}

/**
 * [firstFunctionNameOf] 的单行判定：命中返回函数名，未命中（空行/注释/指令/非 @ 行/被禁用）返回 null。
 *
 * 首行 BOM（\uFEFF）必须剥掉：SAF 读出的 UTF-8 文件常带 BOM，不剥则首函数头匹配不到、entry 取名
 * 偏移到第二个函数（仅伤 I7 定位信息；SystemVariableBootstrap 同款先例）。BOM 剥掉后再全行 trim
 * （[ErbPreprocessor.process] 的合同：content 需已 trim；尾部空白同样裁掉，指令判定与 @ 判定都不受影响）。
 */
private fun functionNameAt(preprocessor: ErbPreprocessor, lineIndex: Int, rawLine: String): String? {
    val content = rawLine.trimStart('\uFEFF', ' ', '\t').trimEnd()
    val usable = content.isNotEmpty() && !preprocessor.process(content, lineIndex + 1) &&
        !preprocessor.disabled && !content.startsWith(";") && content.startsWith("@")
    if (!usable) return null
    val body = content.substring(1)
    var i = 0
    while (i < body.length && body[i] !in " \t(,") i++
    return body.substring(0, i).trim().ifEmpty { null }
}

/**
 * 编译期符号表（[PatchCompiler] 的 `symbolTable` 参数）：
 *
 * 1. **CSV 全集**（[GameDataLoader]）：运行期注册表里真实存在的系统/CSV 变量逐条
 *    声明（[com.eratw.port.core.vars.VarDef.toVarInfo] 同源）——补丁解析期可见的变量集
 *    与运行期一致，不多不少；目录缺失时 [GameDataLoader.load] 返回 null，跳过
 *    （内建符号兜底仍在）。
 * 2. **base 全局 `#DIM`**（侧车 `global-dims` 段原文重解析，[DimParser] 同一口径）：
 *    base 的 ERH/ERB 全局声明（含 `#DIM CONST` 常量名）进表，补丁引用它们不再
 *    「未定义标识符」。声明失败 = 侧车与补丁编译器口径脱节，明确失败不静默跳过。
 * 3. **base 方法三分**（侧车 `method-types` 的 I/S 桶，[BootMetadata.knownMethodTypes]）：
 *    表达式位调用 base 方法需要返回类型；U 桶不声明（保守明确失败，波 0 缺口②的口径）。
 *
 * **判定维持（ERA-W4 复核，导入链残余差异两条；全部明确失败方向、无静默错值，
 * 语义待真机口上实测核对，不脑补收口）**：
 * 1. base `#DIM CONST` 常量在补丁里按变量引用解析（运行期查表），而 PC 全量编译
 *    可能把它折值进指令——同源差异待真机口上实测核对（C1 类尾 TODO 的宏展开同族）。
 *    卡点 = 真机上行为分歧的取证样本；无样本前改折值口径 = 脑补 PC 侧行为。
 * 2. 变量下标里的名字键（`CFLAG:ARG:口上セレクタ`）解析期走 [com.eratw.port.core.expr.Parser]
 *    的 indexOwner 保守放行路径，与全量编译「CSV 名字表命中与否」的严格判定有差：
 *    打错名字在补丁侧要到运行期才报错（不静默错值，方向安全）。收口 = Parser
 *    下标判定面收紧，属 core 车道所有权 ⇒ 需组长接线。
 */
/**
 * 侧车 global-dims 灌装的容忍模式（R7-D3 冒烟 P0）：真产物侧车对 global-dims
 * **原文保真**，其中本就存在「含函数调用的常量表达式 / 行内注释」等非严格解析
 * 形态（实测 80 条；原版 C# 对非 SingleLongTerm 同样不折叠进编译期常量，运行期处理）。
 * 这些条目跳过 = 补丁里引用它们得到「未定义变量」的**明确失败**（方向安全，与
 * 静默错值相反）；失败条目逐条进告警（I7：文件:行 + 原文），不再一条失败整链死。
 */
internal fun ModImportController.buildPatchSymbolTable(
    metadata: BootMetadata,
    csvDir: File?,
    /** `ConfigKey.UseERD`：与全量编译同门（关 ⇒ 折叠面不含 ERD 表，只折系统名表）。 */
    useERD: Boolean = true,
): SymbolTableBuild {
    val sym = SymbolTable()
    val dimCfg = metadata.dimParseConfig
    declareConstNames(sym, dimCfg)
    // 常量关键字折叠的数据面：设备端与全量编译同源（CSV 目录 + ERB 下的 ERD 表），
    // 只是这里按设备现盘装载，不再吃编译机快照。
    val gameData = csvDir?.let { GameDataLoader.load(it.toPath()) }
    if (gameData != null) declareCsvVariables(sym, gameData)
    // 只重算尺寸常量折叠表，其余解析口径**原样继承侧车 dim-config**——尤其是
    // systemSaveInBinary：丢掉它会退成 false，把 base 里合法的
    // `#DIM CHARADATA SAVEDATA X, n` 判成「非二进制存档下 SAVEDATA 不能是 CHARADATA」
    // 而整条跳过 ⇒ 补丁引用 CHILDNAME/REQUEST_DISHNAME 就是「未定义的标识符」
    // （2026-11 蕾米莉亚色情特化 v1.3 实测：78 条假跳过里 73 条即此因）。
    val cfg = dimCfg.copy(intConstants = sizeConsts(dimCfg.macros, dimCfg.intConstants))
    val warnings = declareGlobalDims(sym, metadata.globalDims, cfg)
    declareMethodTypes(sym, metadata)
    declareBareFunctions(sym, metadata)
    return SymbolTableBuild(sym, warnings, keywordLookupOf(gameData, csvDir, useERD))
}

/**
 * ERH `#DIM CONST` 的**名字**先进符号表（侧车 const / str-const 两段就是它们折叠后的值表）：
 * 原版解析期靠 nameDic 认出「这是个常量」，口上里 `CASE 桜花道的鳥居`、`MAX_DIARY_PAGE` 这类裸常量名
 * 就是这么命中的。只灌值表不灌名字 ⇒ 解析期「未定义的标识符」整包死（2026-11 蕾米莉亚色情特化 v1.3
 * 实测第一抛）。声明在最前：CSV 与 global-dims 两段随后若出现同名条目，会以更精确的 spec
 * （真实维数/初值）覆盖这里的标量保守形态（declareVariable 后写覆盖前写）。
 */
private fun declareConstNames(sym: SymbolTable, dimCfg: DimParseConfig) {
    for (name in dimCfg.intConstants.keys) {
        sym.declareVariable(name, OperandType.INT, 0, isCharacterData = false, isConst = true)
    }
    for (name in dimCfg.strConstants.keys) {
        sym.declareVariable(name, OperandType.STR, 0, isCharacterData = false, isConst = true)
    }
}

/** CSV 全集：运行期注册表里真实存在的系统/CSV 变量逐条声明（[com.eratw.port.core.vars.VarDef.toVarInfo] 同源）。 */
private fun declareCsvVariables(sym: SymbolTable, gameData: GameData) {
    for (def in gameData.registry.all()) {
        val info = def.toVarInfo()
        sym.declareVariable(info.name, info.operandType, info.dimension, info.isCharacterData, info.isConst)
    }
}

/**
 * base 全局 `#DIM` 原文重解析进符号表（[DimParser] 同一口径）。
 *
 * 侧车 global-dims 灌装的容忍模式（R7-D3 冒烟 P0）：真产物侧车对 global-dims **原文保真**，其中本就存在
 * 「含函数调用的常量表达式 / 行内注释」等非严格解析形态（实测 80 条；原版 C# 对非 SingleLongTerm 同样
 * 不折叠进编译期常量，运行期处理）。这些条目跳过 = 补丁里引用它们得到「未定义变量」的**明确失败**
 * （方向安全，与静默错值相反）；失败条目逐条进告警（I7：文件:行 + 原文），不再一条失败整链死。
 */
private fun declareGlobalDims(
    sym: SymbolTable,
    globalDims: List<BootMetadata.RawDim>,
    cfg: DimParseConfig,
): List<String> {
    val warnings = ArrayList<String>()
    var skippedBadDims = 0
    for (raw in globalDims) {
        try {
            val keyword = raw.raw.substringBefore(' ', raw.raw).uppercase()
            val spec = DimParser.parse(keyword, raw.raw.substringAfter(' ', "").trim(), isPrivate = false, config = cfg)
            sym.declareVariable(
                spec.name,
                // 三态判序与全量预扫描同源（CorpusScan.kt:242）：`#DIMF`（4.981 浮点声明）
                // 若折成 INT，补丁里对它的读写会落整型列 ⇒ 静默错值。isFloat 必须先判
                // （DimSpec 的两个布尔位「都 false 不代表整数」，UserVariables.kt:72）。
                when {
                    spec.isFloat -> OperandType.FLOAT
                    spec.isStr -> OperandType.STR
                    else -> OperandType.INT
                },
                spec.dimension,
                // CHARADATA 位原样带给符号表（与 erbcc 全量预扫 CorpusScan 的
                // global.declareVariable 同口径）：口上里 `CHILDNAME:16:ARG` 这类
                // 「下标+角色」二维取用要靠它才解析得过。
                isCharacterData = spec.isCharaData,
                isConst = spec.isConst,
            )
        } catch (expected: Exception) {
            // 侧车原文保真 ⇒ 非严格形态在预期内：任何解析异常都降级成本条告警（不回退整链）。
            skippedBadDims++
            val rawPrefix = raw.raw.take(WARNING_RAW_PREFIX_LIMIT)
            val reason = expected.message ?: expected::class.simpleName
            warnings += "侧车 global-dims 跳过（${raw.file}:${raw.line}）$rawPrefix —— $reason"
        }
    }
    if (skippedBadDims > 0) {
        warnings += "侧车 global-dims 共跳过 $skippedBadDims 条非严格解析条目（原版运行期处理形态，见告警明细）"
    }
    return warnings
}

/** base 方法三分（侧车 `method-types` 的 I/S 桶）+ `#FUNCTIONF` 的浮点返回补声明。 */
private fun declareMethodTypes(sym: SymbolTable, metadata: BootMetadata) {
    for ((name, type) in metadata.knownMethodTypes()) {
        when (type) {
            OperandType.INT -> sym.declareFunction(name, OperandType.INT)
            OperandType.STR -> sym.declareFunction(name, OperandType.STR)
            else -> Unit // UNKNOWN：不声明 = 表达式位调用保守明确失败（禁静默降级）
        }
    }
    // `#FUNCTIONF`（4.981 第三种 MethodType）在侧车 `method-types` 段只有 UNKNOWN，
    // 但 `function` 段逐条带 `returnsFloat` —— 名字类型按它补声明成 FLOAT。不补的话
    // 补丁里 `F()` 解析成整型调用：全量侧同一声明是 FLOAT（CorpusScan.kt:180
    // `FUNCTIONF -> OperandType.FLOAT`），裸浮点调用在整型落点会明确失败；补丁侧则
    // 保持整型节点、运行期按整型读浮点方法的返回（恒 0）= 静默错值。
    for (m in metadata.functions) {
        if (m.isMethod && m.returnsFloat) sym.declareFunction(m.key, OperandType.FLOAT)
    }
}

/** base 普通函数（非方法、非事件）补进表达式位存在性表（2026-11 蕾米莉亚包实测）。 */
private fun declareBareFunctions(sym: SymbolTable, metadata: BootMetadata) {
    // LineParser 在 SET/IF 表达式位调用 `@IS_HERE(TARGET)` 时经 resolveFunction 判存在，
    // 不声明 = 「未定义的标识符」整包死。类型钉 INT：ExprCallTable 把它们归
    // nonMethodLabels（不降级、保持 FuncCall 节点交运行期重入通道），解析期类型位
    // 不参与编译产物——与 RealCorpusPatchSmokeTest 装置复刻面同步（改一处须同步另一处）。
    val methodKeys = metadata.knownMethodTypes().keys
    for (m in metadata.functions) {
        if (m.isEvent || m.isMethod || m.key in methodKeys) continue
        sym.declareFunction(m.key, OperandType.INT)
    }
}

/**
 * 解析期常量关键字折叠面（`VariableStrArgTerm.cs:57-69`）：常量字符串下标必须在这里折成整数，否则补丁
 * 运行期按名查盘上 CSV——盘上表旧/半截就抛「…csv 中未定义关键字」。数据面缺（CSV 读不到）时保持 null：
 * 回退成旧的运行期查表，报错语义不变。
 */
private fun keywordLookupOf(gameData: GameData?, csvDir: File?, useERD: Boolean): ((String, Int, String) -> Long?)? =
    gameData?.let { data ->
        val gameRootForFold = csvDir?.parentFile?.toPath()
        val systemNames = data.registry.all().mapTo(HashSet()) { it.name.uppercase() }
        val erdTables = if (useERD && gameRootForFold != null) {
            runCatching { UserKeywordTables.foldSnapshot(gameRootForFold, systemNames) }
                .getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        ConstantKeywordResolver(data.registry, erdTables + data.registry.systemKeywordTables())::resolve
    }

/** [buildPatchSymbolTable] 的出口：符号表 + 侧车灌装告警（并入导入结果 `parseWarnings`）。 */
internal data class SymbolTableBuild(
    val table: SymbolTable,
    val warnings: List<String>,
    /** 常量关键字的解析期折叠闭包；null = 数据面缺，回退运行期查表。 */
    val keywordLookup: ((String, Int, String) -> Long?)? = null,
)

/**
 * mods 目录里的补丁产物名（静态清单，报告页用；文件名序，[ModStore.compareNames]）。
 * 扩展名判定只引用 [ModPatchLoader.hasPatchExtension]（R7-D1 任务③：判定口径的
 * 唯一权威在 core-vm 装载器侧，app 面不再自持复制；列目录与排序的口径不变）。
 */
internal fun ModImportController.patchFileNamesIn(modsDir: File): List<String> {
    val files = if (modsDir.isDirectory) {
        modsDir.listFiles { f -> f.isFile && ModPatchLoader.hasPatchExtension(f.name) }
    } else {
        null
    }
    return files?.map { it.name }?.sortedWith { a, b -> ModStore.compareNames(a, b) } ?: emptyList()
}

/** 诊断串里随包 sidecar 原文的展示上限：超出只截前缀，避免一条警告撑爆日志行。 */
private const val WARNING_RAW_PREFIX_LIMIT = 80
