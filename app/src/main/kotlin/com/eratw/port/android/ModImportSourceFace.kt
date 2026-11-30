package com.eratw.port.android

import java.io.File

/**
 * E3-2 第 1 片（纯搬移）：导入链的**扫描后判定与空包路由**。
 *
 * 搬的是 [ModImportController.import] 里 ⓪‴ 那一段（非 zip 容器失败面 / 混选告警 / 空解包
 * zip 的四条去向 / 源面定型）。搬出来只把「扫描结果 → 继续编译 or 整次收口」的判据收在
 * 一处，`import()` 只剩相位序列。
 *
 * ## 为什么解包循环没跟着搬（照实记，别让下一波以为漏了）
 *
 * 循环里有两处刻意的 `catch (e: Exception)`（加密/损坏的分面判据：先判「能救的加密包」，
 * 救不了才落到解包失败面）。收窄异常类型就是改行为；原样搬进新文件又会被 detekt 增量闸算
 * 成**本 lane 新增**的 `TooGenericExceptionCaught`（与载体段同一类债，见 `BOARD` 在册）。
 * 所以循环逐字留在控制器原处、判据不动，本片只搬它之后**不含泛型 catch** 的决策段。
 * 这不是「拆不干净」，是规矩④：不改行为就过不了闸的代码，先留着并登记。
 *
 * ## 路由顺序即合同（谁先判会改文案与落盘面）
 *
 * 1. 一个可编译源都没有、只有非 zip 容器 ⇒ [ModImportFailureKind.ARCHIVE]（点名容器族）；
 * 2. 有可编译源 ⇒ 被跳过的容器只出告警（不静默少一块）；
 * 3. 空解包 zip：成品包（`<pkg>.manifest` + `<pkg>.erbm`）→ 纯 DEX 代码包（`code.mod` +
 *    `<pkg>.manifest`）→ 带 `code.mod` 却无源（fail-closed）→ 纯资源包载体 → 既有空包失败面。
 *    前三者各有自己的导入合同与定向用例；谁先判会改变落盘面与文案。
 *
 * 纯资源包载体的整段实现（`importWithoutSources` / `importPureAssetPack` / 写载体件）仍留在
 * 控制器：它带着 4 条存量 detekt（LongMethod / ReturnCount ×2 / TooGenericExceptionCaught），
 * 收窄同样要先证明不改行为。本文件只经 [carrier] 回调转进去，不复制第二份实现。
 */

/** 解包循环产出的五个面（控制器里的五个 ArrayList，按值传进来，不共享可变引用）。 */
internal class ScannedSources(
    val flat: List<PickedModFile>,
    val archiveZips: List<ByteArray>,
    val charaTemplates: List<ModZip.Entry>,
    val emptyUnpackZips: List<PickedModFile>,
    val unsupportedArchives: List<Pair<String, ModArchiveFormats.Format>>,
)

/** 路由结论：要么源面定型可以继续编译，要么整次导入已经收口。 */
internal sealed interface SourceScanOutcome {

    /** [sorted] = 编译输入（文件名序）；[warnings] = 混选时被跳过的容器告警（要上成功页）。 */
    class Ready(val sorted: List<PickedModFile>, val warnings: List<String>) : SourceScanOutcome

    /** 本次导入到此为止（失败面或另一份导入合同的成功面）。 */
    class Short(val outcome: ModImportOutcome) : SourceScanOutcome
}

/**
 * 扫描后判定的唯一入口（[ModImportController.import] 的 ⓪‴ 相位）。
 *
 * [carrier] = 纯资源包载体路由的实现（控制器里的 `importWithoutSources`，保持 private）：
 * 本文件只决定「什么时候轮到它」，不复制它的判据。
 */
internal fun ModImportController.routeScannedSources(
    scanned: ScannedSources,
    copy: ModImportCopy,
    modRuntimeEnabled: Boolean,
    carrier: (List<PickedModFile>, List<ByteArray>, ModImportCopy, Boolean) -> ModImportOutcome,
): SourceScanOutcome {
    // 「不静默少一块」：混合选择里被跳过的容器必须上屏（与落盘名去重告警同一条通道）。
    val archiveWarnings = scanned.unsupportedArchives.map { (name, format) ->
        copy.fill(copy.archiveSkippedWarningFormat, name, format.label)
    }
    return when {
        // 整批都解不开 ⇒ 玩家真正需要的是「先解压 / 重打成 zip」这句指路。
        scanned.flat.isEmpty() && scanned.unsupportedArchives.isNotEmpty() -> {
            val (name, format) = scanned.unsupportedArchives.first()
            SourceScanOutcome.Short(
                failed(ModImportFailureKind.ARCHIVE, copy.fill(copy.archiveUnsupportedFormat, name, format.label)),
            )
        }
        scanned.flat.isEmpty() && scanned.emptyUnpackZips.isNotEmpty() ->
            routeEmptyUnpacks(scanned, copy, modRuntimeEnabled, carrier)
        // 多文件的装载序 = 文件名序（C1 TODO-⑥：调用方按文件名排序喂入）；与 ModStore.compareNames
        // 同源，保证「同一目录两张面同序」的三方口径。zip 条目的 `/` 参与逐字符比较。
        else -> SourceScanOutcome.Ready(sortSourceFiles(scanned.flat), archiveWarnings)
    }
}

/**
 * 空解包 zip 的去向，**顺序即合同**：成品包 → 纯 DEX 代码包 → 带 `code.mod` 无源
 * （fail-closed）→ 纯资源包载体 → 既有失败面。
 *
 * `firstNotNullOfOrNull` 与原来的「逐个试、认下第一个」等价（成品包只认第一个命中的；
 * DEX 扫描在 `NotDexPack` 时才继续下一个 zip）。
 */
private fun ModImportController.routeEmptyUnpacks(
    scanned: ScannedSources,
    copy: ModImportCopy,
    modRuntimeEnabled: Boolean,
    carrier: (List<PickedModFile>, List<ByteArray>, ModImportCopy, Boolean) -> ModImportOutcome,
): SourceScanOutcome {
    val rt2Dir = File(modStore.modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
    return packagedRoute(scanned, rt2Dir, copy, modRuntimeEnabled)
        ?: dexRoute(scanned, rt2Dir, copy, modRuntimeEnabled)
        ?: codeModWithoutSourceRoute(scanned, copy)
        ?: SourceScanOutcome.Short(
            carrier(scanned.emptyUnpackZips, scanned.archiveZips, copy, modRuntimeEnabled),
        )
}

/** ERAFIN-C3：成品包（zip 根级 `<pkg>.manifest` + 同名 `<pkg>.erbm`）先判，跳过编译链。 */
private fun ModImportController.packagedRoute(
    scanned: ScannedSources,
    rt2Dir: File,
    copy: ModImportCopy,
    modRuntimeEnabled: Boolean,
): SourceScanOutcome? =
    scanned.emptyUnpackZips.firstNotNullOfOrNull { zip ->
        ModFinC3PackagedImport.packagedPairOf(zip.bytes)?.let { packaged ->
            SourceScanOutcome.Short(
                ModFinC3PackagedImport.importPackagedModule(zip, packaged, rt2Dir, copy, modRuntimeEnabled),
            )
        }
    }

/** Wave 3C：纯 DEX 代码包（根级 `code.mod` + `<pkg>.manifest`，无 ERB 源、无 `.erbm`）。 */
private fun ModImportController.dexRoute(
    scanned: ScannedSources,
    rt2Dir: File,
    copy: ModImportCopy,
    modRuntimeEnabled: Boolean,
): SourceScanOutcome? =
    scanned.emptyUnpackZips.firstNotNullOfOrNull { zip ->
        when (val dexScan = ModDexPackImport.scan(zip.bytes)) {
            is DexPackScan.NotDexPack -> null
            is DexPackScan.Malformed -> {
                val rejected = CodeArtifactRejectedException(ModImportFailureKind.IDENTITY, dexScan.reason)
                SourceScanOutcome.Short(
                    failed(
                        rejected.kind,
                        copy.fill(copy.codeArtifactStageFailedFormat, failureDetailText(rejected)),
                        rejected,
                    ),
                )
            }
            is DexPackScan.Match ->
                SourceScanOutcome.Short(
                    ModDexPackImport.importPack(zip, dexScan.shape, rt2Dir, copy, modRuntimeEnabled),
                )
        }
    }

/**
 * 代码产物面 fail-closed：包内声明带 `code.mod` 却没有可编译的口上源 ⇒ 无法确定包身份，
 * 既装不了代码产物也不能静默丢掉（与 ④‴ 同口径，不新增玩家可见字面量）。
 */
private fun ModImportController.codeModWithoutSourceRoute(
    scanned: ScannedSources,
    copy: ModImportCopy,
): SourceScanOutcome? =
    if (scanned.emptyUnpackZips.any { CODE_MOD_ENTRY in ModZip.entryNames(it.bytes) }) {
        val rejected = CodeArtifactRejectedException(
            ModImportFailureKind.STORAGE,
            "包内带有 $CODE_MOD_ENTRY 条目但没有可编译的口上源（ERB/ERH），无法确定代码产物归属",
        )
        SourceScanOutcome.Short(
            failed(
                rejected.kind,
                copy.fill(copy.codeArtifactStageFailedFormat, failureDetailText(rejected)),
                rejected,
            ),
        )
    } else {
        null
    }
