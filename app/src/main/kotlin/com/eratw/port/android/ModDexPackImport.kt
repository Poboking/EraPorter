package com.eratw.port.android

import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ModuleDescriptor
import java.io.File

/**
 * Wave 3C 纯 DEX 代码包的识别形态（外层 zip 根级 `code.mod` + `<pkg>.manifest`，无 ERB 源、
 * 无 `.erbm` 容器）。
 *
 * 与 [ModFinC3PackagedImport] 的 [ModFinC3PackagedImport.PackagedPair] 并列：成品包是「编译产物
 * 两件套」（manifest + 容器），纯 DEX 包是「代码载体 + manifest」（`code.mod` 内层自带
 * `classes.dex` 与内层 manifest.json）。两者都不需要编译链，但落盘面与身份闸不同：
 * 纯 DEX 包的第三方代码只经 [ModImportCodeArtifacts] / [ModCodeStore] 落 `mods/rt2/code/`。
 *
 * @property packageId 三方对账后的包身份（`<pkg>.manifest` 文件名前缀，与 descriptor 声明相等）。
 * @property descriptor 解码后的包声明（版本 / 入口类 / 编译面都在这里，装载期读它）。
 * @property manifestBytes 原始 manifest 字节（透传给 [persistDexCarrier]，绝不重新编码）。
 */
internal class DexPackShape(
    val packageId: String,
    val descriptor: ModuleDescriptor,
    val manifestBytes: ByteArray,
)

/** 一只 zip 的纯 DEX 代码包识别结论（[NotDexPack] 时调用方维持既有路径逐位不变）。 */
internal sealed interface DexPackScan {
    /** 命中纯 DEX 代码包形态，[shape] 已过文件名 / 解码 / 身份三条闸。 */
    data class Match(val shape: DexPackShape) : DexPackScan

    /**
     * 形态命中但**不可信**（多份 carrier / 多份 manifest / 包名非法 / manifest 解不开 / 身份错配）：
     * 调用方必须 fail-closed 拒收，盘面零写入。
     */
    data class Malformed(val reason: String) : DexPackScan

    /** 不是纯 DEX 代码包（缺 `code.mod` 或缺 manifest）：调用方维持既有行为（含既有拒收面）。 */
    data object NotDexPack : DexPackScan
}

/**
 * Wave 3C 纯 DEX 代码包导入（modgen `pack-dex` 产物的导入端闭环）。
 *
 * ## 合同（与 [ModFinC3PackagedImport] 同一条 fail-closed 红线）
 *
 * 1. 形态：外层 zip **根级**恰好一份 `code.mod` 与恰好一份 `<pkg>.manifest`（目录项不计）。
 * 2. 三方 packageId 一致：`<pkg>.manifest` 文件名前缀 == ManifestCodec 解码出的 descriptor.packageId
 *    == `code.mod` 内层 manifest.json 的 packageId（第三条由
 *    [ModImportCodeArtifacts.stage] 的 `declaredPackageId` 参数在暂存期核对）。
 *    任一不等 = [DexPackScan.Malformed]，导入链未触达、盘面零残留。
 * 3. 落盘：代码产物走 [ModCodeStore]（`mods/rt2/code/<pkg>/…`），载体走
 *    `mods/rt2/<pkg>.manifest` + 空名单 provenance `<pkg>.sources`（与纯资源包同形，
 *    见 [ModPackageInventory] 的载体判据），**不写空 `.erbm`**。
 * 4. 信任：导入只落产物，不写 `.trusted`；装载期照旧由 [ModDexGate] / [ModTrustStore] 拦。
 *
 * ## 与既有路径的边界
 *
 * - 只有 `code.mod`、没有 `<pkg>.manifest` 的包：返回 [DexPackScan.NotDexPack]，落回控制器既有的
 *   「无源拒收」面（[ModImportController] ⓪ 后的 code.mod 拒收分支），行为逐字不变。
 * - 同时带 `.erbm` 的包：更早被 [ModFinC3PackagedImport.packagedPairOf] 认成成品包，本文件不介入。
 * - 带 ERB/ERH 源的包：根本不会走到本文件的调用点（`flat` 非空即走编译链）。
 */
internal object ModDexPackImport {

    /**
     * 只扫条目名与 manifest 字节（不落盘、不暂存）：识别 + 三方身份前两方在此定形。
     *
     * @throws java.util.zip.ZipException 坏 / 截断 / 加密的 zip（调用方：控制器在 ⓪ 相位已解包过
     *   同一份字节，预览面用 runCatching 兜）。
     * @throws ModZipGuard.Rejected 过不了既有五道闸的 zip（同上）。
     */
    fun scan(zipBytes: ByteArray): DexPackScan {
        val roots = ModZip.entryNames(zipBytes).filter { isRootEntryName(it) }
        val codeModNames = roots.filter { it.equals(CODE_MOD_ENTRY, ignoreCase = true) }
        val manifestNames = roots.filter { it.endsWith(MANIFEST_ENTRY_SUFFIX, ignoreCase = true) }
        if (codeModNames.isEmpty() || manifestNames.isEmpty()) return DexPackScan.NotDexPack
        return manifestShapeOf(zipBytes, codeModNames.size, manifestNames)
    }

    /**
     * 形态已命中后的身份定形（三条闸：条目唯一性 / 包名合法 / manifest 解码与对账）。
     *
     * 与 [scan] 拆开只为把「不是本形态」的早退留在入口：这里每个失败面都是 [DexPackScan.Malformed]。
     */
    private fun manifestShapeOf(
        zipBytes: ByteArray,
        codeModCount: Int,
        manifestNames: List<String>,
    ): DexPackScan {
        val manifestName = manifestNames.singleOrNull()
        val packageId = manifestName?.dropLast(MANIFEST_ENTRY_SUFFIX.length)
        val manifestBytes = manifestName?.let { name ->
            ModZip.entriesWhere(zipBytes) { it == name }.singleOrNull()?.bytes
        }
        return when {
            codeModCount > 1 ->
                DexPackScan.Malformed("代码包内有多份 $CODE_MOD_ENTRY，无法确定用哪一份")
            manifestNames.size > 1 ->
                DexPackScan.Malformed("代码包内有多份 $MANIFEST_ENTRY_SUFFIX 条目，无法确定用哪一份")
            packageId == null || !ModEnablement.isValidPackageId(packageId) ->
                DexPackScan.Malformed("代码包名不合法：${packageId ?: manifestName}（只允许字母数字与 . _ -，且不得以符号开头）")
            manifestBytes == null -> DexPackScan.Malformed("代码包缺 $manifestName 条目")
            else -> decodedShapeOf(packageId, manifestBytes)
        }
    }

    /** 解码 manifest 并核对 descriptor 声明与文件名前缀（第三方对账的第三、四方合在此处）。 */
    private fun decodedShapeOf(packageId: String, manifestBytes: ByteArray): DexPackScan {
        val descriptor = try {
            ManifestCodec.decode(manifestBytes)
        } catch (e: IllegalArgumentException) {
            return DexPackScan.Malformed("代码包 manifest 解不开：${packagedDetailText(e)}")
        }
        return if (descriptor.packageId == packageId) {
            DexPackScan.Match(DexPackShape(packageId, descriptor, manifestBytes))
        } else {
            DexPackScan.Malformed("代码包身份对账失败：manifest 声明 ${descriptor.packageId}，文件名是 $packageId")
        }
    }

    /**
     * 导入一只已识别为纯 DEX 代码包的 zip（整条相位链，失败一律折 [ModImportOutcome.Failed]）。
     *
     * 身份闸、暂存面与落盘面逐段 fail-closed；只有成功路径写正式名（暂存面 discard 先于失败上抛）。
     */
    fun importPack(
        zip: PickedModFile,
        shape: DexPackShape,
        rt2Dir: File,
        copy: ModImportCopy,
        modRuntimeEnabled: Boolean,
    ): ModImportOutcome = try {
        installDexPack(zip, shape, rt2Dir, copy, modRuntimeEnabled)
    } catch (e: PackagedImportException) {
        failedPackaged(e.kind, e.message ?: e.kind.name, e)
    }

    /**
     * 相位链本体（写序说明见函数内注释）：
     * 暂存资源面 → 暂存代码产物 → 代码产物 commit → 载体（provenance + manifest）原子提交 →
     * 资源面 commit。代码产物先于 manifest 落盘：反过来「manifest 在场、代码缺」是启动期整链拒载的
     * 半成品，而「代码在场、manifest 缺」由 [ModCodeReclaim] 按孤儿产物回收（自愈方向一致，零砖化）。
     */
    private fun installDexPack(
        zip: PickedModFile,
        shape: DexPackShape,
        rt2Dir: File,
        copy: ModImportCopy,
        modRuntimeEnabled: Boolean,
    ): ModImportOutcome {
        val packageId = shape.packageId
        val versionChange = versionChangeOf(installedManifestOf(rt2Dir, packageId)?.version, shape.descriptor.version)
        val assetPlan = stagedPackagedAssets(zip, packageId, rt2Dir, copy)
        val codePlan = try {
            stagedPackagedCode(zip, packageId)
        } catch (e: PackagedImportException) {
            assetPlan.staged?.discard()
            throw e
        }
        try {
            commitDexPackCode(codePlan, assetPlan, rt2Dir, copy)
            persistDexCarrier(rt2Dir, packageId, shape.manifestBytes, copy)
        } catch (e: PackagedImportException) {
            assetPlan.staged?.discard()
            throw e
        }
        val (resourceEntryCount, warnings) = commitDexPackAssets(assetPlan, rt2Dir, copy)
        return ModImportOutcome.Imported(
            ImportedPatchDetail(
                patchFileName = packageId + MOD_CODE_ARTIFACT_EXTENSION,
                functionCount = 0,
                instructionCount = 0,
                entryFunction = "",
                sourceFileNames = emptyList(),
                parseWarnings = warnings,
                modRuntimeOffHint = if (modRuntimeEnabled) null else copy.modRuntimeOffHint,
                resourceEntryCount = resourceEntryCount,
                resourceWarnings = assetPlan.warnings.toList(),
                versionChange = versionChange,
                codePackOnly = true,
            ),
        )
    }

    /** 外层 zip 的 manifest 条目后缀（根级、大小写不敏感）。 */
    private const val MANIFEST_ENTRY_SUFFIX = ".manifest"
}

/**
 * 外层 zip 的**根级**条目判据：非空名、不以分隔符结尾（目录项），也不含分隔符。
 *
 * 与 [ModFinC3PackagedImport.packagedPairOf] 的「根级」口径一致：`sub/<pkg>.manifest` 不算
 * 本包的 manifest（解包器会把它当普通文件，导入端不认）。
 */
private fun isRootEntryName(name: String): Boolean =
    name.isNotEmpty() && !name.endsWith('/') && !name.endsWith('\\') && '/' !in name && '\\' !in name
