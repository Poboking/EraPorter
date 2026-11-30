package com.eratw.port.android

import com.eratw.port.core.patch.ManifestCodec
import java.io.File
import java.io.IOException

/**
 * Wave 3C 纯 DEX 代码包的**相位函数**（internal：主文件 [ModDexPackImport] 按序收口）。
 *
 * 单独成文件的理由与 [ModFinC3PackagedImportPhases] 同款：detekt `TooManyFunctions` 的 file 阈值
 * （11）——识别/编排与落盘相位分居，两文件都停在阈值内。
 *
 * ## 相位清单
 *
 * 1. 代码产物落盘 = [commitDexPackCode]（`code.mod` 已由 [stagedPackagedCode] 暂存并核过内层身份）。
 * 2. 载体原子提交 = [persistDexCarrier]（空名单 provenance + manifest 两件一次 swap，切换前自检）。
 * 3. 资源面收尾 = [commitDexPackAssets]（失败只降级成告警，不改导入成败，与既有资源面同口径）。
 *
 * 全部相位函数 fail-closed：失败折 [PackagedImportException]（单点 [failPackaged]），只有成功路径写正式名。
 */

/**
 * 代码产物 commit（`mods/rt2/code/<pkg>/…` + `.codeid` 身份侧车）。
 *
 * 纯 DEX 包的 `code.mod` 是必需件：暂存面返回 null（内层无 carrier）在合同里不成立，
 * 按 IDENTITY 拒收而不是静默落一个没有代码的包。
 */
internal fun commitDexPackCode(
    codePlan: ModImportCodeArtifacts.Staged?,
    assetPlan: ModImportAssets.Plan,
    rt2Dir: File,
    copy: ModImportCopy,
) {
    if (codePlan == null) {
        assetPlan.staged?.discard()
        failPackaged(
            ModImportFailureKind.IDENTITY,
            "代码包缺 $CODE_MOD_ENTRY 内层产物",
            IOException("纯 DEX 代码包没有可落盘的代码产物"),
        )
    }
    try {
        codePlan.commit(ModCodeStore(rt2Dir), rt2Dir)
    } catch (e: ModCodeIntegrityException) {
        codePlan.discard()
        assetPlan.staged?.discard()
        failPackaged(
            ModImportFailureKind.IDENTITY,
            copy.fill(copy.codeArtifactCommitFailedFormat, packagedDetailText(e)),
            e,
        )
    } catch (e: IOException) {
        codePlan.discard()
        assetPlan.staged?.discard()
        failPackaged(
            ModImportFailureKind.STORAGE,
            copy.fill(copy.codeArtifactCommitFailedFormat, packagedDetailText(e)),
            e,
        )
    }
}

/**
 * 载体两件一次原子提交：`<pkg>.sources`（空名单 provenance，编码与纯资源包同源）+ `<pkg>.manifest`
 * （原始字节透传）。
 *
 * 不写 `.erbm`：纯 DEX 包没有编译容器，写空容器反而会让装载链拿一个坏容器去解码。切换前自检
 * （[validateDexCarrier]）在 staged 临时文件上完成，任一环节失败由事务回滚旧件（同 id 覆盖时保旧版本）。
 */
internal fun persistDexCarrier(
    rt2Dir: File,
    packageId: String,
    manifestBytes: ByteArray,
    copy: ModImportCopy,
) {
    val sourcesBytes = ModPackageInventory.sourcesBytes(emptyList())
    val failure = runCatching {
        ModArtifactTransaction.commit(
            rt2Dir,
            listOf(
                ArtifactPiece(packageId + ModPackageInventory.SOURCES_EXTENSION, sourcesBytes),
                ArtifactPiece(packageId + ModPackageInventory.MANIFEST_EXTENSION, manifestBytes),
            ),
            validate = { staged -> validateDexCarrier(staged, packageId, sourcesBytes, manifestBytes) },
        )
    }.exceptionOrNull() ?: return
    // 校验钩子失败 = 产物本身不可信（IDENTITY，与读回对账同口径）；其余 = 落盘 IO（STORAGE）。
    val identityHeld = failure is ModArtifactTransaction.ValidationFailed
    val format = if (identityHeld) copy.verifyWrittenFailedFormat else copy.artifactSaveFailedFormat
    val kind = if (identityHeld) ModImportFailureKind.IDENTITY else ModImportFailureKind.STORAGE
    failPackaged(kind, copy.fill(format, packagedDetailText(failure)), failure)
}

/** 载体切换前自检：manifest 回读解码 + packageId 对账 + 字节一致性 + provenance 空名单。 */
private fun validateDexCarrier(
    staged: List<StagedPiece>,
    packageId: String,
    sourcesBytes: ByteArray,
    manifestBytes: ByteArray,
) {
    val byName = staged.associateBy { it.name }
    val manifestEntry = byName.getValue(packageId + ModPackageInventory.MANIFEST_EXTENSION)
    val manifest = ManifestCodec.decode(manifestEntry.bytes)
    check(manifest.packageId == packageId) { "manifest 校验未通过：期望 $packageId，实为 ${manifest.packageId}" }
    check(manifestEntry.bytes.contentEquals(manifestBytes)) { "代码包 manifest 落盘字节与导入字节不一致" }
    check(byName.getValue(packageId + ModPackageInventory.SOURCES_EXTENSION).bytes.contentEquals(sourcesBytes)) {
        "代码包 provenance 必须是空名单（无留档源）"
    }
}

/**
 * 资源面收尾（`.assets/` 与旁挂媒体）：落盘失败只降级成告警（与 [finalizePackagedSurfaces] 同口径），
 * 不改导入成败——资源面问题不该让一份能跑的代码包整包回滚。
 */
internal fun commitDexPackAssets(
    assetPlan: ModImportAssets.Plan,
    rt2Dir: File,
    copy: ModImportCopy,
): Pair<Int, List<String>> {
    var resourceEntryCount = 0
    val warnings = ArrayList(assetPlan.warnings)
    val staged = assetPlan.staged
    if (staged != null) {
        try {
            staged.commit(rt2Dir)
            resourceEntryCount = staged.entryCount
        } catch (e: IOException) {
            staged.discard()
            warnings += copy.fill(copy.resourceCommitFailedFormat, packagedDetailText(e))
        }
    }
    return resourceEntryCount to warnings
}
