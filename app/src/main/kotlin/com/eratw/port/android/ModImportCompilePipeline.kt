package com.eratw.port.android

import com.eratw.port.core.config.ConfigKey
import com.eratw.port.core.config.ConfigStore
import com.eratw.port.core.config.EffectiveConfig
import com.eratw.port.core.config.EmueraConfigParser
import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.expr.OperandType
import com.eratw.port.core.frontend.RenameDictionary
import com.eratw.port.core.mod.ErbModuleContainer
import com.eratw.port.core.mod.PatchImportTranscoder
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.WriteGrantDeclaration
import com.eratw.port.core.stmt.SymbolTable
import com.eratw.port.platform.storage.ModStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

// 导入链的编译/编码相位与产物落盘（原 ModImportController.kt 尾部管线）。

internal class PatchCompileOutput(
    val result: PatchCompiler.PatchResult,
    val symbolWarnings: List<String>,
    val renameWarnings: List<String>,
)

/** [ModCompileException] 的唯一 `throw` 出口：各相位函数只调本函数，不各写一条 throw。 */
internal fun failCompile(
    kind: ModImportFailureKind,
    message: String,
    cause: Throwable? = null,
): Nothing = throw ModCompileException(kind, message, cause)

/** 把编译相位的意外异常折成 [ModCompileException]（本链已折好的原样透传，其余按 UNEXPECTED）。 */
internal fun Throwable.rethrowCompileFailureOr(copy: ModImportCopy): Nothing {
    if (this is ModCompileException) throw this
    failCompile(
        ModImportFailureKind.UNEXPECTED,
        copy.fill(copy.compileUnexpectedFormat, this::class.simpleName ?: "null", message ?: "null"),
        this,
    )
}

// ---- ③ 编译（M2-4 裁定 2：只编本次导入的源，留档源不再拉进并集）----
// 每次导入独立成包；同一源集合重导 = 同 packageId = 原地替换。多口上包组合
// 由链接期 LinkOrder 解决（era-arch-v61u.md:75「不再需要源码」）。
internal fun ModImportController.compilePatch(
    base: BaseCompileContext,
    importSources: List<PickedModFile>,
    gameRoot: File,
    copy: ModImportCopy,
    progress: ModImportProgressTracker? = null,
): PatchCompileOutput {
    // entry 跨源回退（B4，2026-11 整包导入实测）：排序第一的文件可能整文件在
    // [SKIPSTART] 块内（群友整合包的 M_KOJO_K16_5_IMAGE.ERB 排最前、全文件被跳过，
    // PatchCompiler 同样不编译它）——按装载序找第一个能提供 @ 函数头的源；全部为空
    // 才报 COMPILE。旧实现只看第一个文件，整包在「入口函数不存在」上死。
    // 宏表 = base 侧车 dimParseConfig.macros，与 PatchCompiler 编译期同一张表
    // （ERA-W4 收口，见 [firstFunctionNameOf] KDoc）。
    val entry = importSources.firstNotNullOfOrNull {
        firstFunctionNameOf(it.text, base.metadata.dimParseConfig.macros.keys)
    } ?: failCompile(ModImportFailureKind.COMPILE, copy.fill(copy.noEntryFunctionFormat, importSources.size))
    // 侧车灌装告警（R7-D3 P0：global-dims 容忍模式的失败条目明细）在 try 内赋值、
    // 块外并入 parseWarnings——I7 口径：告警不拦截导入，但必须可上屏可定位。
    var symbolWarnings: List<String> = emptyList()
    var renameWarnings: List<String> = emptyList()
    val result = try {
        // D2：配置 + 符号表 + 换名字典这批「每包都一样」的派生读数按现盘戳共享（批导入 N 项
        // 只派生一次；单包导入 sharedCompile = null ⇒ 现派生，行为与 D2 之前逐字相同）。
        // 语义等价依据见 [ModBatchCompileCache] 类头与 `ModImportBatchD2Test` 的逐字节用例。
        val inputs = sharedCompile?.derivedOf(gameRoot) { buildCompileInputs(base, gameRoot) }
            ?: buildCompileInputs(base, gameRoot)
        val effective = inputs.effective
        val symbolBuild = inputs.symbol
        symbolWarnings = symbolBuild.warnings
        val sources = importSources.map { PatchCompiler.SourceFile(relPath = it.displayName, text = it.text) }
        val useRename = effective.useRenameFile
        // 同名非事件函数重复定义的装载期告警门（U8-② / L26）：原版门 =
        // `!label.IsEvent && Config.WarnNormalFunctionOverloading`（spec: ErbLoader.cs:466；
        // 键缺省 false，spec: ConfigData.cs:99），4.981 出厂 emuera.config 第 48 行是
        // `DUPLICATED FUNCTIONS WARNING:YES` ⇒ 出厂行为不变；玩家关掉开关后，导入报告
        // 不再刷「同名覆盖」告警（覆盖语义不变，仍是后定义者生效）。
        val warnDuplicateFunctions = effective.bool(ConfigKey.WarnNormalFunctionOverloading)
        val renameDic = inputs.rename
        renameWarnings = inputs.renameWarning?.let { listOf(it) } ?: emptyList()
        PatchCompiler(
            base.metadata,
            base.baseCounts,
            symbolBuild.table,
            renameDic = renameDic,            // 常量关键字下标解析期折成整数（原版装载期 Restructure 同相位）；
            // 不喂则补丁里 `M_CFLAG:LOCAL:…` 退回运行期按名查盘上 CSV。
            constantKeywordLookup = symbolBuild.keywordLookup,
            // 同名非事件函数重复定义告警按玩家配置门控（出厂 YES ⇒ 行为不变）。
            warnNormalFunctionOverloading = warnDuplicateFunctions,
            // 2026-11-23 KI 改判（BOARD KI-2）：撞名覆盖不再需要前置判据——原 R7-① 参数
            // `overrideDeclarable`（base 侧车给得出签名指纹才放行覆盖，给不出整包硬拒）已随
            // 链接期三态改判（SymbolCatalog.build diagnostics 告警放行）撤销：撞名一律按覆盖
            // 装载 + 告警（原版语义 = 后装载者胜出，spec: LabelDictionary.cs:107-113、
            // ErbLoader.cs:466-475），缺指纹键的 ABI 未校验告警由转码降级清单汇进导入告警面。
        )
            .also { progress?.enter(ModImportStage.COMPILE, importSources.size) }
            .compile(sources, entry)
            .also { progress?.finishStage() }
    } catch (e: PatchCompiler.PatchCompileException) {
        failCompile(ModImportFailureKind.COMPILE, e.message ?: copy.compileFailedFallback, e)
    } catch (e: IllegalArgumentException) {
        // PatchCompiler.compile 的 require（补丁源为空 / entry 为空）同属编译面。
        failCompile(ModImportFailureKind.COMPILE, e.message ?: copy.compileFailedFallback, e)
    }
    return PatchCompileOutput(result, symbolWarnings, renameWarnings)
}

/**
 * 一次导入里**与包无关**的编译输入：生效配置 + 补丁符号表 + `[[替换名]]` 字典。
 *
 * 抽成函数只为让 D2 的共享缓存有一处可缓存的读数（[ModBatchCompileCache.Derived]）：
 * 这三样都从 `gameRoot` 的现盘数据面派生（`emuera.config` 三档链 + `CSV/` + 侧车 global-dims
 * + `ERB` 下的 `.ERD` 表），同一批里逐字相同。缓存键 = [ModBatchCompileCache.stampOf] 的现盘戳，
 * 失效判据见该类类头。
 *
 * **判据不变的前提**：本函数只读盘、不写盘、不吃本次包的任何输入（`importSources` 与
 * 「谁是 entry」都在 [compilePatch] 里，不进这里）——所以缓存命中与现派生必须产出逐字节
 * 相同的产物，这正是 `ModImportBatchD2Test` 钉的那条。
 */
private fun ModImportController.buildCompileInputs(
    base: BaseCompileContext,
    gameRoot: File,
): ModBatchCompileCache.Derived {
    // 生效配置一口取定：`useERD` 决定补丁编译的折叠面是否含 ERD 表
    // （与全量编译 CorpusCompile 的 `ConfigKey.UseERD` 门同源）。
    val deviceConfig = ConfigStore()
    EmueraConfigParser.loadChainFromDisk(gameRoot.toPath(), deviceConfig)
    val effective = EffectiveConfig.of(deviceConfig)
    val symbol = buildPatchSymbolTable(
        base.metadata,
        base.csvDir,
        useERD = effective.bool(ConfigKey.UseERD),
    )
    // `[[替换名]]` 字典与全量编译同源（CSV/_Rename.csv）：口上包大量写 `CASE [[比基尼套装]]`，
    // 不喂字典则 `[[` 漏到词法器撞 LexicalAnalyzer.cs:809-813 的 RenameDic==null 分支，整包解析
    // 失败（2026-11 蕾米莉亚包实测）。CONFIG-WIRE U7：装载按 `useRenameFile` 门控
    // （spec: Process.cs:261-274 只在开关开时 `LoadEraExRenameFile`）——开关关时喂字典反而是
    // 偏离原版；开关开而文件缺席保持 null 并留痕（原版 PrintError MissingRename，Process.cs:270-273）。
    val useRename = effective.useRenameFile
    val rename = if (useRename) RenameDictionary.load(base.csvDir?.toPath()) else null
    val renameWarning = if (useRename && rename == null && base.csvDir != null) {
        "USE _RENAME.CSV FILE:YES 但 CSV/_Rename.csv 不存在，[[置換名]] 不展开" +
            "（原版 PrintError MissingRename，spec: Process.cs:270-273）"
    } else {
        null
    }
    return ModBatchCompileCache.Derived(effective, symbol, rename, renameWarning)
}

// ---- ④ 进口即转码：窗口补丁 → 零基线 Module + RT2 manifest（M2-4 裁定 1）----
// 产物经既有生产装配路消费（mods/rt2 单向配对 → ModChainAssembly → linker →
// plan → GameSession），运行期单管线；不再写 kojo-imports.patch。
internal fun ModImportController.encodeArtifacts(
    base: BaseCompileContext,
    files: List<PickedModFile>,
    compiled: PatchCompileOutput,
    copy: ModImportCopy,
    spec: ArtifactSpec,
    /**
     * C1：已解析的磁盘身份（[ModPackageIdentity.resolve] 的结论；导入 = 台账 / 内容哈希，
     * 重编 = 盘上包名）。null = 由源名单现算，行为与 C1 之前逐字相同。
     */
    identity: String? = null,
): CompiledModuleArtifacts {
    val program = compiled.result.program
    val baseCounts = base.baseCounts
    val packageId = identity ?: packageIdFor(files.map { it.diskName })
    val transcoded = runCatching {
        PatchImportTranscoder.transcode(
            compiled.result,
            baseCounts,
            base.metadata.functions.associate { it.index to it.key },
            packageId,
            // 同一个查询口直递转码器：编译期判「能不能覆盖」与转码期取「覆盖的指纹」
            // 必须是同一份数据，不留第二口径。末位 = 包清单的可选收窄声明
            // （有清单才有；null = 按同名自动推导）。
            PatchImportTranscoder.OverrideInputs(base.baseSignatures, spec.declaredOverrides),
        )
    }.getOrElse { e ->
        if (e is IllegalArgumentException) {
            failCompile(ModImportFailureKind.COMPILE, e.message ?: copy.compileFailedFallback, e)
        } else {
            failCompile(
                ModImportFailureKind.UNEXPECTED,
                copy.fill(copy.compileUnexpectedFormat, e::class.simpleName ?: "null", e.message ?: "null"),
                e,
            )
        }
    }
    // 版本号 / min-api / write-grants 由导入端赋值，不交给转码器（core 层保持零策略）：转码器
    // 产出的 descriptor 版本恒为历史默认值、min-api 恒 0、write-grants 恒空表，这里按包元数据
    // 读到的作者声明覆盖后再编码（min-api 只在非 0 时由 ManifestCodec 升 `/6` 并写段，
    // write-grants 只在非空时升 `/8`，空时字节与老包逐字相同）。
    validateImportWriteGrants(base, spec.writeGrants)
    val descriptor = transcoded.descriptor.copy(
        version = spec.version,
        minApi = spec.minApi,
        writeGrants = spec.writeGrants,
        // C2：依赖声明随产物进 manifest（RT2MANIFEST 的 `requires` 段，core 既有格式，零格式改动）。
        requires = spec.requires,
    )
    val erbmBytes = runCatching { ErbModuleContainer.encode(transcoded.module) }.getOrElse { e ->
        failCompile(ModImportFailureKind.COMPILE, copy.fill(copy.artifactEncodeFailedFormat, failureDetailText(e)), e)
    }
    val manifestBytes = runCatching { ManifestCodec.encode(descriptor) }.getOrElse { e ->
        failCompile(ModImportFailureKind.COMPILE, copy.fill(copy.artifactEncodeFailedFormat, failureDetailText(e)), e)
    }
    return CompiledModuleArtifacts(
        packageId = packageId,
        erbmBytes = erbmBytes,
        manifestBytes = manifestBytes,
        report = CompiledModuleReport(
            functionCount = program.functions.size,
            overrideCount = transcoded.descriptor.overrideFunctions.size,
            instructionCount = program.instructionCount - baseCounts.instructionCount,
            entryFunction = compiled.result.entryFunction,
            parseWarnings = compiled.result.parseWarnings + compiled.symbolWarnings +
                compiled.renameWarnings +
                // 2026-11-23 KI 改判（BOARD KI-2）：降级覆盖键告警——base 侧车无该键签名指纹，
                // 覆盖照常装载（链接期 last-wins 放行）但 ABI 未校验，玩家可见（KI-4 报错页复用）。
                transcoded.degradedOverrideKeys.map { key ->
                    "覆盖函数 $key 在本体侧车无签名指纹，按覆盖装载但 ABI 未校验——" +
                        "若该函数形参/返回通道与本体不一致，报错在运行期，请向口上作者反馈"
                },
        ),
    )
}

/**
 * 编码相位的「产物落盘口径」：覆盖声明 + 版本号 + min-api 段 + write-grants 段。
 *
 * 收成一个参数而不是各自占位，是为了不把 [encodeArtifacts] 的参数表继续拉长（detekt
 * 参数表上限）；四者同属「这次导入要写进 manifest 的口径」，不是四个独立概念。
 */
internal class ArtifactSpec(
    val declaredOverrides: List<String>?,
    val version: String,
    val minApi: Int,
    /** ModDX4-B1：随产物 manifest 落盘的受控写授权（重编保真携带；导入路径恒空表）。 */
    val writeGrants: List<WriteGrantDeclaration> = emptyList(),
    /**
     * C2：作者声明的硬依赖，原样写进产物 manifest 的 `requires` 段。
     *
     * 不做二次加工、不在此判存在性/版本——装配期由 `ModuleLinkOrder` 用**同一份语法**裁决
     * 存在性与版本区间；导入端只在装前体检里按「包在不在」拒装（见 `requiresFailureMessage`）。
     */
    val requires: List<String> = emptyList(),
)

/**
 * 声明期 write-grants 校验（ModDX4-B1，ModImportController 的 manifest 解析/校验段）：
 * 坏 grant（键不存在 / 类型不符 / 角色变量 / 不可寻址形态 / 常量）**整包导入拒**
 * （[ModCompileException] / COMPILE 面，与编译失败同一收口 —— 无任何产物落盘）。
 *
 * 目录真源 = [buildPatchSymbolTable] 的 base 变量表（CSV 数据面 + 侧车 global-dims，与补丁
 * 编译器解析期同一张表）；只在 grants 非空时才构建（今天 100% 的导入包 grants 为空表，
 * 代价为零路径 —— 与 `installedManifestOf` 回落同类的惰性防御）。校验判据与装载相位
 * [ModDx4WriteGate.build] 同一清单，逐条对齐：那边是运行时授权闸的声明面兜底，这边在
 * 导入链入口就点名原因。
 */
internal fun ModImportController.validateImportWriteGrants(
    base: BaseCompileContext,
    grants: List<WriteGrantDeclaration>,
) {
    if (grants.isEmpty()) return
    val table = buildPatchSymbolTable(base.metadata, base.csvDir, useERD = false).table
    for (grant in grants) {
        val reason = importGrantRejectionReason(table, grant) ?: continue
        throw ModCompileException(ModImportFailureKind.COMPILE, reason)
    }
}

/**
 * 单条 grant 的导入期校验（判据清单与装载相位 [ModDx4WriteGate.build] 逐条对齐）：
 * 非法返回点名原因的拒绝文案，合法返回 null。懒链逐条求值、首个命中即拒绝原因，
 * 单一 return 构成 detekt ReturnCount 合规形；判据与装载相位两侧对齐，改一处须同步另一处。
 */
private fun importGrantRejectionReason(
    table: com.eratw.port.core.stmt.SymbolTable,
    grant: WriteGrantDeclaration,
): String? {
    val info = table.resolveVariable(grant.name, null)
    val checks = listOf<() -> String?>(
        {
            if (info == null) {
                "write-grants 键不存在：${grant.name}（base 变量表里没有这个名字；坏 grant 整包导入拒）"
            } else {
                null
            }
        },
        {
            if (checkNotNull(info).isCharacterData) {
                "write-grants 键是角色变量：${grant.name}（角色变量写不在写面 v1；坏 grant 整包导入拒）"
            } else {
                null
            }
        },
        {
            val dimension = checkNotNull(info).dimension
            if (dimension > 1) {
                "write-grants 键不可按名寻址：${grant.name}（$dimension 维变量，" +
                    "本写面只达 0 维标量与 1 维非角色数组；坏 grant 整包导入拒）"
            } else {
                null
            }
        },
        {
            if (checkNotNull(info).isConst) {
                "write-grants 键是常量：${grant.name}（CSV/GAMEBASE 常量与 #DIM CONST 不可写；" +
                    "坏 grant 整包导入拒）"
            } else {
                null
            }
        },
        {
            if (checkNotNull(info).operandType == OperandType.FLOAT) {
                "write-grants 键类型不符：${grant.name}（引擎定义是 FLOAT，本写面只有 INT/STR 两通道；" +
                    "坏 grant 整包导入拒）"
            } else {
                null
            }
        },
        {
            if ((checkNotNull(info).operandType == OperandType.STR) != grant.isStr) {
                "write-grants 键类型不符：${grant.name}（引擎定义是 ${checkNotNull(info).operandType}，" +
                    "授权写的是 ${if (grant.isStr) "STR" else "INT"}；不隐式转换，坏 grant 整包导入拒）"
            } else {
                null
            }
        },
    )
    return checks.firstNotNullOfOrNull { check -> check() }
}

internal object ModArtifactIo {
    // ------------------------------------------------------------------
    // 落盘与读回校验：只依赖参数、不碰控制器实例状态，故放顶层（也让控制器类体积
    // 停在 detekt LargeClass 阈值内；.patch 不能走 ModStore.save，那边只收 .ERB 源文件面）。
    // ------------------------------------------------------------------

    /**
     * 原子落盘一份导入产物：同目录 `.tmp` → fsync → rename（镜像 [ModStore] 的原子性
     * 口径）。目标已存在（同集合重导 = 同 packageId）= 整份替换；任何失败都清理临时
     * 文件，目录里不会出现半截产物。
     *
     * `internal`（原 private）：ERAFIN-C3 成品包合同（[ModFinC3PackagedImport]）与编译链
     * 共用同一条原子落盘缝——成品包「直接落盘」不是第二套写盘实现，是同一份 tmp+fsync+rename。
     */
    fun saveArtifact(dir: File, name: String, bytes: ByteArray) {
        ensureArtifactDir(dir)
        val target = File(dir, name)
        val tmp = File(dir, "$name.${System.nanoTime()}.tmp")
        var placed = false
        try {
            writeDurable(tmp, bytes)
            replaceArtifactFile(tmp, target)
            placed = true
        } finally {
            if (!placed) tmp.delete()
        }
    }

    /** 建产物目录（`mkdirs` 失败再复核一次：并发建目录时 mkdirs 返回 false 但目录已存在）。 */
    private fun ensureArtifactDir(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建目录：${dir.absolutePath}")
        }
    }

    /** 写满并 fsync（不 fsync 的 rename 在断电后可能留下零字节产物）。 */
    private fun writeDurable(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    /** 同目录换名；目标已存在（同集合重导 = 同 packageId）先删再换，两段都可能抛 IOException。 */
    private fun replaceArtifactFile(tmp: File, target: File) {
        if (tmp.renameTo(target)) return
        if (target.exists() && !target.delete()) {
            throw IOException("无法替换既有导入产物：${target.name}")
        }
        if (!tmp.renameTo(target)) throw IOException("无法落盘导入产物：${target.name}")
    }

    /**
     * 切换前校验（[ModArtifactTransaction] 的 validate 钩子）：容器走真 [ErbModuleContainer.decode]
     * （摘要 + 记录区全量校验），manifest 走真 [ManifestCodec.decode]，provenance 与内容指纹侧车
     * 按字节对账；四者 packageId/内容必须与本次派生值一致。校验对象是 staged 临时文件 —— 不通过
     * 时正式名一个字节都没动（比旧「落盘后读回」早一档，坏字节进不了正式名）。读不出 / 解不开 /
     * 对不上都在这里抛，调用方按 [ModArtifactTransaction.ValidationFailed] 折 IDENTITY。
     *
     * 文件名从 packageId + [ModPackageInventory] 的扩展名现场派生：与落盘侧同源，不在参数里重复名字。
     */
    fun verifyStagedPackage(
        staged: List<StagedPiece>,
        packageId: String,
        sourcesBytes: ByteArray,
        fingerprintBytes: ByteArray,
    ) {
        val byName = staged.associateBy { it.name }
        val erbmName = packageId + ModPackageInventory.MODULE_EXTENSION
        val manifestName = packageId + ModPackageInventory.MANIFEST_EXTENSION
        val sourcesName = packageId + ModPackageInventory.SOURCES_EXTENSION
        val fingerprintName = packageId + ModPackageInventory.FINGERPRINT_EXTENSION
        val module = decodeStaged(byName, erbmName, "模块容器", ErbModuleContainer::decode)
        check(module.packageId == packageId) {
            "模块容器 packageId 不符：期望 $packageId，实为 ${module.packageId}（$erbmName）"
        }
        val descriptor = decodeStaged(byName, manifestName, "manifest", ManifestCodec::decode)
        check(descriptor.packageId == packageId) {
            "manifest packageId 不符：期望 $packageId，实为 ${descriptor.packageId}（$manifestName）"
        }
        val sourcesStaged = byName[sourcesName] ?: throw IOException("provenance 暂存件缺失：$sourcesName")
        check(sourcesStaged.bytes.contentEquals(sourcesBytes)) {
            "provenance 内容与本次留档源名单不符：$sourcesName"
        }
        val fingerprintStaged = byName[fingerprintName] ?: throw IOException("内容指纹 暂存件缺失：$fingerprintName")
        check(fingerprintStaged.bytes.contentEquals(fingerprintBytes)) {
            "内容指纹与本次留档源不符：$fingerprintName"
        }
    }

    /** 取 staged 件并解码；缺失 / 解码异常统一折成点名该件的 [IOException]。 */
    private fun <T> decodeStaged(
        byName: Map<String, StagedPiece>,
        name: String,
        label: String,
        decode: (ByteArray) -> T,
    ): T {
        val piece = byName[name] ?: throw IOException("$label 暂存件缺失：$name")
        return runCatching { decode(piece.bytes) }.getOrElse { cause ->
            throw IOException("$label 暂存件解码失败：$name（${failureDetailText(cause)}）", cause)
        }
    }
}

/**
 * 附加面 best-effort 落盘：写失败只回一条 WARN，不回退已成功的主面（同主链 ⑤‴ / ⑤″ 口径）。
 * 返回 null = 写成功；返回文案 = 该文案并进 WARN 清单上屏。
 */
internal inline fun bestEffortWrite(failurePrefix: String, write: () -> Unit): String? =
    runCatching { write() }.exceptionOrNull()?.let { failurePrefix + failureDetailText(it) }

/**
 * 媒体资源面落盘（ADR-014 S4）：与 `.assets` 同口径——失败只留 WARN、不回退已成功的源留档/
 * 产物/`.assets`；`.media` 清单换名与旧文件清理都在 [ModImportMediaAssets.Staged.commit] 内
 * 完成（失败尽力回滚，KDoc 已声明不承诺强事务）。
 *
 * 提为文件级（而非 [ModImportController] 成员）是为了压该类 `LargeClass` 行数闸（实测 602/600）。
 */
internal fun commitMedia(
    plan: ModImportMediaAssets.Plan,
    copy: ModImportCopy,
    warnings: MutableList<String>,
) {
    val staged = plan.staged ?: return
    runCatching { staged.commit() }.onFailure { e ->
        staged.discard()
        warnings += copy.fill(copy.mediaCommitFailedFormat, failureDetailText(e))
    }
}

/**
 * 无代码产物分支的身份侧车清理：`null` = 干净（含本来就没有），非 null = 删不掉，调用方折
 * STORAGE 整包拒导。
 *
 * 放在类外只为把 [ModImportController] 的类体行数留在 detekt LargeClass 阈值内——它仍是导入链
 * ⑤‴ 的一段（`ModCodeIdentity.clear` 的失败面包装）。
 */
internal fun clearCodeIdentity(rt2Dir: File, packageId: String): IOException? =
    if (ModCodeIdentity.clear(rt2Dir, packageId)) {
        null
    } else {
        IOException("代码身份侧车删除失败：${ModCodeIdentity.fileName(packageId)}")
    }

/**
 * 导入链 ⑤‴ 代码产物收尾：落盘（含 `<diskPkg>.codeid` 侧车）或反向清理旧侧车，失败面整包拒导。
 *
 * 返回 `null` = 已就绪/已清理；非 null = 本次导入失败（兄弟面暂存已 discard、异常已打栈）。
 * 搬到类外是为了类体行数闸（同 [clearCodeIdentity]），语义与失败分类逐条不变：
 * - [ModCodeIntegrityException]（内容寻址/只读/侧车被篡改）⇒ IDENTITY；
 * - 其余 IO / 侧车写失败 ⇒ STORAGE。
 */
internal fun ModImportCodeArtifacts.Staged?.finalizeCodeArtifact(
    rt2Dir: File,
    packageId: String,
    copy: ModImportCopy,
    assetPlan: ModImportAssets.Plan,
    mediaPlan: ModImportMediaAssets.Plan,
): ModImportOutcome.Failed? {
    val failure: Pair<ModImportFailureKind, Throwable>? = if (this != null) {
        runCatching { commit(ModCodeStore(rt2Dir), rt2Dir) }
            .exceptionOrNull()
            ?.let { cause ->
                discard()
                val kind = if (cause is ModCodeIntegrityException) {
                    ModImportFailureKind.IDENTITY
                } else {
                    ModImportFailureKind.STORAGE
                }
                kind to cause
            }
    } else {
        clearCodeIdentity(rt2Dir, packageId)?.let { ModImportFailureKind.STORAGE to it }
    }
    val (kind, cause) = failure ?: return null
    assetPlan.staged?.discard()
    mediaPlan.staged?.discard()
    cause.printStackTrace()
    return ModImportOutcome.Failed(kind, copy.fill(copy.codeArtifactCommitFailedFormat, failureDetailText(cause)))
}

/**
 * A1 undo-log：四件套提交前快照代码产物面（`code/<pkg>/` 整树 + `<pkg>.codeid` 字节）。
 *
 * 为什么必须有：代码产物内容寻址、只增不改，`Staged.commit` 会写新 `.codeid` 并（旧行为）
 * 删同包旧版本；四件套事务提交失败回滚后，若不补偿就留下「旧版本被删 + 新地址键成孤儿 +
 * `.codeid` 指向新身份」的坏引用。本快照让失败支能原样写回，成功支直接丢弃。
 * 快照落在系统临时目录，不进包成员面、不被启动 GC 扫到；返回 null = 无需补偿。
 */
internal fun snapshotCodeFace(rt2Dir: File, packageId: String): CodeFaceSnapshot? = runCatching {
    val codeDir = File(File(rt2Dir, MOD_CODE_DIR_NAME), packageId)
    val idFile = File(rt2Dir, ModCodeIdentity.fileName(packageId))
    val idAbsent = !idFile.isFile
    val backup = if (codeDir.isDirectory) {
        Files.createTempDirectory("eratw-codeface-").toFile().also { it.copyRecursivelyBackup(codeDir) }
    } else {
        null
    }
    CodeFaceSnapshot(backup, if (idAbsent) null else idFile.readBytes(), idAbsent)
}.getOrNull()

/** 代码产物面快照：`backupDir` = code 树副本（null=无树），`idBytes`/`idAbsent` 描述 `.codeid` 原状。 */
internal data class CodeFaceSnapshot(
    internal val backupDir: File?,
    internal val idBytes: ByteArray?,
    internal val idAbsent: Boolean,
)

/** 四件套提交失败后调用：撤销本次对代码产物面的改动，恢复「旧版完整 + 引用自洽」。全程不抛。 */
internal fun CodeFaceSnapshot?.restoreOnFourPieceFailure(rt2Dir: File, packageId: String) {
    val snap = this ?: return
    val codeDir = File(File(rt2Dir, MOD_CODE_DIR_NAME), packageId)
    runCatching {
        codeDir.walkBottomUp().forEach { it.setWritable(true); it.delete() } // 先清掉本次新增地址键
        snap.backupDir?.copyRecursively(codeDir, overwrite = true)
    }
    val idFile = File(rt2Dir, ModCodeIdentity.fileName(packageId))
    when {
        snap.idBytes != null -> runCatching { idFile.writeBytes(snap.idBytes) }
        snap.idAbsent -> runCatching { if (idFile.exists()) idFile.delete() }
        else -> Unit // 快照时存在但读不出的稀有态：保守不动
    }
}

/** 四件套提交成功后调用：丢弃 undo-log 快照，保留本次已落的代码产物面。 */
internal fun CodeFaceSnapshot?.discardAfterFourPieceSuccess() {
    this?.backupDir?.let { runCatching { it.deleteRecursively() } }
}

/** 只读产物在 Windows 上挡 delete：快照先把整树摘只读再拷（destination 保持可写）。 */
private fun File.copyRecursivelyBackup(source: File) {
    source.walkTopDown().forEach { it.setWritable(true) }
    source.copyRecursively(this, overwrite = true)
}

// ---- 编译链入口（E3 纯搬移：原 ModImportController 的成员，搬成扩展后函数体逐字未改）----
// 为什么归本文件：它只是「读 base → 调 compilePatch → 定 spec → encodeArtifacts」这条管道的
// 入口，与下面的各相位函数是同一件事的四段；留在控制器里会让「编译」这件事横跨两个文件。
/**
 * 源 → 零基线模块产物的完整编译链（② base 上下文 + ③ 编译 + ④ 转码/编码）。
 *
 * 从 [import] 里原样抽出（M2-4 裁定 1/2 的相位）：导入把这里产出的字节按 ⑤ 的写序
 * 整包落盘，重编（[ModRecompiler]）把这里产出的 `.erbm` / `.manifest` 与内容指纹侧车
 * 原位原子替换。两个调用方共用这一份实现——编译/转码/编码只有这一条路，不另写编译器调用。
 *
 * [files] 必须是**已排序、已按落盘名去重**的源（[import] 的 `deduped`；重编直接读
 * `.sources` 名单，名单本身就是导入时去重后的落盘名序）：本函数不再排序/去重；
 * packageId 由 [files] 的 diskName 集合算定（[packageIdFor]）。
 *
 * 失败一律抛 [ModCompileException]，kind 值域 = [ModImportFailureKind]：调用方按
 * 自己的收口口径折回（import → [ModImportOutcome.Failed]，重编 → `RecompileResult.Failed`），
 * 两边对外的「失败不留半截产物」承诺一致。
 */
internal fun ModImportController.compileToModule(
    files: List<PickedModFile>,
    copy: ModImportCopy = ModImportCopy.ZH,
    /**
     * 作者声明面（覆盖收窄 / 版本号 / 引擎下限）。三者的「没说」各有回落口径，见
     * [ModuleDeclarations]；缺省 `ModuleDeclarations()` = 三样都没说（重编路径）。
     */
    declared: ModuleDeclarations = ModuleDeclarations(),
    /**
     * 进度出口（导入路径传控制器的 tracker，重编路径缺省 null = 零开销）。
     * 只做相位播报，不参与任何判定：**[progress] 为 null 与不为 null 的产物必须逐字节相同**。
     */
    progress: ModImportProgressTracker? = null,
    /**
     * 已解析的磁盘身份（C1，见 [ModPackageIdentity.resolve]）。导入路径传台账解析结果、
     * 重编路径传盘上包名：两种「本次落哪个身份」都不该由源文件名集合二次推算。
     * null = 由源名单现算（单包工具的旧调用口径，行为与 C1 之前逐字相同）。
     */
    identity: String? = null,
): CompiledModuleArtifacts {
    progress?.enter(ModImportStage.BASE_CONTEXT)
    // D2：批内共享 base 上下文（[ModBatchCompileCache] 戳命中即零成本）；单包导入
    // sharedCompile = null ⇒ 现读，行为与 D2 之前逐字相同。
    val base = runCatching {
        sharedCompile?.baseOf(gameRoot) { baseSource.read(gameRoot) } ?: baseSource.read(gameRoot)
    }.getOrElse { e ->
        failCompile(ModImportFailureKind.STORAGE, copy.fill(copy.readBaseFailedFormat, failureDetailText(e)), e)
    }
    progress?.enter(ModImportStage.SYMBOL_TABLE)
    val compiled = runCatching { compilePatch(base, files, gameRoot, copy, progress) }
        .getOrElse { e -> e.rethrowCompileFailureOr(copy) }
    // 三个回落共用一次旧 manifest 读点：导入路径作者声明齐全（不读盘），重编路径三者皆空
    // （读一次旧 descriptor 同时拿 version / minApi / requires，与 BU 的版本回落同口径）。
    val rt2Dir = File(modStore.modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
    val packageId = identity ?: packageIdFor(files.map { it.diskName })
    val installed = if (declared.version == null || declared.minApi == null || declared.requires == null) {
        installedManifestOf(rt2Dir, packageId)
    } else {
        null
    }
    val effectiveVersion = declared.version ?: installed?.version ?: PACK_META_FALLBACK_VERSION
    val effectiveMinApi = declared.minApi ?: installed?.minApi ?: 0
    // ModDX4-B1：write-grants 的重编保真（口径与 version / minApi 同形）——重编不该把已
    // 声明的授权悄悄抹掉（作者改源重编后包会突然全部未授权）。导入路径恒空表（v1 无
    // 导入端声明载体：ERB 转码描述符不带 grants，pack.json 亦无该键）。
    val effectiveWriteGrants = installed?.writeGrants ?: emptyList()
    val spec = ArtifactSpec(
        declaredOverrides = declared.overrides,
        version = effectiveVersion,
        minApi = effectiveMinApi,
        writeGrants = effectiveWriteGrants,
        // C2：依赖声明的重编保真——导入路径恒有作者声明（pack.json 缺失时是空表），
        // 重编路径没声明就沿用盘上旧产物的（不许把已声明的依赖悄悄清空）。
        requires = effectiveRequiresOf(declared, installed),
    )
    progress?.enter(ModImportStage.ENCODE)
    return encodeArtifacts(base, files, compiled, copy, spec, identity).also { progress?.finishStage() }
}

