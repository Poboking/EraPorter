package com.eratw.port.android

import java.io.File

/**
 * E3-2 第 2 片（纯搬移）：**包元数据 → 身份/前置体检 → 编译 → 源留档**。
 *
 * 原实现是 [ModImportController.import] 里 ②′（包级元数据 / C1 身份 / C2 前置依赖）
 * 与 ②③④（编译 + 转码 + 编码）以及 ①（后置源留档）连续四段。搬出来让 `import()` 只保留
 * 「拿到可落盘产物 or 收口」这一步。
 *
 * ## 判序即语义（与搬移前逐条相同）
 *
 * 1. **元数据读在编译前**：version / min-api / requires 要随编码落进产物 manifest，元数据本身不落盘。
 * 2. **身份解析（C1）**：台账命中复用盘上身份 / 同名源且字节不同才拒 / 同内容重写放行；
 *    拒导直接带失败面收口（判据全在 [ModImportController.resolveImportIdentity]）。
 * 3. **前置依赖（C2）**：缺前置在门口拒、盘上零改动（判据与装配期 `ModuleLinkOrder` 同一语法
 *    权威 `requiresFailureMessage`；`selfPackageId` = 本次产物的 packageId，否则重装同 id 旧包
 *    会把自己算成已满足）。拦而不只告警：缺硬依赖会让装配期整链拒载。
 * 4. **编译链只有一份实现**：[ModImportController.compileToModule]（导入与重编共用），失败种类经
 *    [ModCompileException] 折回本相位。
 * 5. **源留档在编译成功之后**（A4/A-5）：编译失败 = 留档源一个字节未动 = 旧包重编仍产原产物；
 *    存储闸的 fail-fast 预校验仍在编译前（留在 `import()`，那段不写盘）。
 *
 * ## 判据从哪来
 *
 * 行为由 `ModImportBehaviorParityTest` 的固定夹具逐字节/逐条比对；身份五态另有
 * `ModPackageIdentityTest`，前置依赖另有 C2 用例，编译失败面另有 `ModImportControllerTest`。
 *
 * 这里没有 `catch (Exception)`：三个 catch 都是具体类型（IOException / IllegalArgumentException /
 * ModCompileException），搬进新文件不会撞 detekt 的 `TooGenericExceptionCaught` 增量闸。
 */

/** 编译相位的成果：后续资源/代码产物/四件套/成功页都要的读数一次带齐（不重复算）。 */
internal class PreparedCompilation(
    /** 本次包的元数据（资源面 `resources` 声明等下游还要用）。 */
    val packMeta: PackMeta,
    /** CH：自述包名与包内资源目录前缀对不上（玩家可观测的包内事实，成功页 WARN）。 */
    val packMetaWarnings: List<String>,
    /** DC：作者声明的引擎下限高于本机 API（成功页提前告知装配期会被拒载）。 */
    val engineApiWarning: String?,
    /** 包编译期要求的引擎面比本机新（成功页一行 amber；不改导入成败）。 */
    val engineTooOld: EngineSurfaceGap?,
    /** 编译/转码/编码的产物与报告面（`compileToModule` 的唯一返回）。 */
    val built: CompiledModuleArtifacts,
)

/** 相位的两种出口：可继续落盘，或整次导入已经收口。 */
internal sealed interface PrepareOutcome {
    class Ready(val prepared: PreparedCompilation) : PrepareOutcome
    class Short(val outcome: ModImportOutcome) : PrepareOutcome
}

/** 身份 + 前置依赖的体检结论（两者都在编译前、盘上零改动）。 */
private sealed interface IdentityPhase {
    class Ready(val diskId: String) : IdentityPhase
    class Short(val outcome: ModImportOutcome) : IdentityPhase
}

/** 编译相位的输入束（形参束，保持 `compileAndSave` 的可读签名并过 detekt 形参上限）。 */
private class PrepareInput(
    val deduped: List<PickedModFile>,
    val packMeta: PackMeta,
    val declarations: ModuleDeclarations,
    /** 已解析的磁盘身份（C1：可能是复用盘上既有身份）。 */
    val diskId: String,
)

/**
 * 编译相位唯一入口（[ModImportController.import] 的 ②′–① 段）。
 *
 * 元数据在身份体检之前读：作者没声明版本/下限时，[ModuleDeclarations] 的回落口径要用到它们。
 */
internal fun ModImportController.prepareAndCompile(
    deduped: List<PickedModFile>,
    archiveZips: List<ByteArray>,
    declaredOverrides: List<String>?,
    copy: ModImportCopy,
    progress: ModImportProgressTracker,
): PrepareOutcome {
    val packMeta = packMetaOf(archiveZips)
    return when (val identity = resolveIdentityOrDependency(packMeta, deduped, copy)) {
        is IdentityPhase.Short -> PrepareOutcome.Short(identity.outcome)
        is IdentityPhase.Ready -> compileAndSave(
            PrepareInput(
                deduped = deduped,
                packMeta = packMeta,
                // 作者声明面四件套一次收口：谁「没说」由 ModuleDeclarations 的回落口径裁决，
                // 编译链只认「声明 + 盘上旧产物」合成后的有效值。requires 随声明原样进 manifest
                // （C2：装配期 ModuleLinkOrder 用同一份语法裁决，导入端只在门口查「在不在」）。
                declarations = ModuleDeclarations(
                    declaredOverrides,
                    packMeta.version,
                    packMeta.minApi,
                    packMeta.requires,
                ),
                diskId = identity.diskId,
            ),
            copy,
            progress,
        )
    }
}

/**
 * C1 身份解析 + C2 前置依赖体检。两者都在编译前、盘上零改动；判据与失败面文案全部复用既有实现
 * （本函数只决定「先身份、后依赖」的次序）。
 */
private fun ModImportController.resolveIdentityOrDependency(
    packMeta: PackMeta,
    deduped: List<PickedModFile>,
    copy: ModImportCopy,
): IdentityPhase {
    val identity = resolveImportIdentity(modStore.modsDir, packMeta, deduped, copy)
    return when (identity) {
        // 拒导就带着折好的失败面收口（不在这里重新造一句文案）。
        is ImportIdentityResolution.Denied -> IdentityPhase.Short(identity.failure)
        is ImportIdentityResolution.Allowed -> requiresFailureMessage(
            packMeta,
            File(modStore.modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME),
            identity.diskId,
            copy,
        )?.let { IdentityPhase.Short(failed(ModImportFailureKind.DEPENDENCY, it)) }
            ?: IdentityPhase.Ready(identity.diskId)
    }
}

/**
 * 编译 + 后置源留档。编译失败直接收口（此时盘上留档源一个字节未动）；编译成功后先写源留档，
 * 再带上成功页要的三条元数据告警——它们都是纯读，放在这里不改变任何落盘顺序。
 */
private fun ModImportController.compileAndSave(
    input: PrepareInput,
    copy: ModImportCopy,
    progress: ModImportProgressTracker,
): PrepareOutcome {
    val built = try {
        compileToModule(
            files = input.deduped,
            copy = copy,
            declared = input.declarations,
            progress = progress,
            // C1：产物名 = 已解析的磁盘身份（可能是复用盘上既有身份，见身份解析）。
            identity = input.diskId,
        )
    } catch (e: ModCompileException) {
        return PrepareOutcome.Short(failed(e.kind, e.message, e))
    }
    return saveSources(input.deduped, copy, progress)?.let { PrepareOutcome.Short(it) }
        ?: PrepareOutcome.Ready(
            PreparedCompilation(
                packMeta = input.packMeta,
                // CH：自述包名与资源目录前缀对不上是玩家可观测的包内事实；其余未采信原因
                // （缺失/坏档/schema/版本形态）是作者侧问题、玩家无可行动，保持静默。
                packMetaWarnings = input.packMeta.packageIdPrefixWarning(copy)?.let { listOf(it) } ?: emptyList(),
                engineApiWarning = input.packMeta.engineApiGateWarning(copy),
                engineTooOld = input.packMeta.engineSurfaceGap(),
                built = built,
            ),
        )
}

/**
 * ① 后置源留档（A4/A-5）：编译成功之后才把本次源写进 `mods/` 留档面。
 *
 * 后续资源/代码产物/四件套任一相位失败仍保留新源（产物未落或落失败，源是下一轮重编的真相源）；
 * 真正「失败已改源面」的窗口只剩编译之后那几步，而那些步的失败文案都不再声称「未落盘/已回滚」。
 *
 * 返回 null = 全部写成功。两个 catch 都是**具体类型**：IOException = 盘面失败；
 * IllegalArgumentException = 预校验已挡住名字/空/超限，这里只兜竞态下的形态拒收（同为 STORAGE 面）。
 */
private fun ModImportController.saveSources(
    deduped: List<PickedModFile>,
    copy: ModImportCopy,
    progress: ModImportProgressTracker,
): ModImportOutcome.Failed? =
    try {
        progress.enter(ModImportStage.SAVE_SOURCES, deduped.size)
        for ((savedIndex, f) in deduped.withIndex()) {
            progress.advanceTo(savedIndex)
            modStore.save(f.diskName, f.bytes)
        }
        null
    } catch (e: java.io.IOException) {
        failed(ModImportFailureKind.STORAGE, copy.fill(copy.saveSourceFailedFormat, failureDetailText(e)), e)
    } catch (e: IllegalArgumentException) {
        failed(ModImportFailureKind.STORAGE, copy.fill(copy.saveSourceFailedFormat, failureDetailText(e)), e)
    }
