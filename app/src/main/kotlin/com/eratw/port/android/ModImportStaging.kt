package com.eratw.port.android

import com.eratw.port.core.patch.ManifestCodec
import java.io.File
import java.io.IOException

/**
 * E3-2 第 3 片（纯搬移）：导入链的**产物身份复核 + 三面 stage**（资源 / 旁挂媒体 / 代码产物）。
 *
 * 原实现是 [ModImportController.import] 的 ④′/④″/④‴ 连续三段。搬出来让 `import()` 只保留
 * 「拿到可提交的面 or 收口」，三面的判据、文案与失败回收仍在各自实现里
 * （[ModImportAssets] / [ModImportMediaAssets] / [ModImportCodeArtifacts]），本文件只负责编排
 * 与**回收对称性**。
 *
 * ## 顺序即语义（搬移时刻意保持的四件事）
 *
 * 1. **产物名以编译产物为准**：`ManifestCodec.decode(built.manifestBytes).packageId` 必须等于
 *    `built.packageId`，否则 IDENTITY 拒收——绝不用文件名反推包身份。
 * 2. **旧版本读数在落盘之前**：`installedManifestOf(rt2Dir, packageId)?.version` 必须在四件套
 *    落盘前读，否则读到的是本次产物（BU 三态就永远显示「同版本」）。
 * 3. **进入 `STAGE_ASSETS` 之后立刻 `cancellation.seal()`**（B1 判据①②的落点）：这之前的相位
 *    盘上零改动，停下是干净的取消；从这一相位起盘上开始出现**不在四件套事务里**的暂存面
 *    （`.assets` / 媒体 / 代码产物的 tmp 树、角色模板换名、代码产物 commit），中途放弃会留下
 *    没有任何回收路径的半套。封印后取消一律无效，导入照常跑完并报成功。
 *    **本链全程只此一次 seal**——搬移时逐字核对过调用次数，别在别处补第二次。
 * 4. **失败回收对称**：媒体面失败要回收已建好的资源暂存树；代码产物面两种异常（拒收 / IO）
 *    要把资源面与媒体面的暂存树都回收。少一个就是确定性泄漏（启动残留 GC 只清崩溃残留、
 *    带 24h 时间窗与「`.media` 清单在场不删」的保守口径，不能指望它兜失败相位）。
 *
 * ## 为什么是「三面顺序推进 + 单出口」
 *
 * 三面必须**按序**跑（资源面失败就不跑媒体面，媒体面失败要回收资源面）。写成
 * `asset ?: media ?: code` 的 `Failed?` 链：每一项返回 null 表示「这一面就绪，继续下一面」，
 * 非 null 表示收口。好处是回收动作与失败面在同一个 catch 里，不会因为新加一个早退点就漏掉
 * 某个 `discard()`；主函数也因此只有一个出口（detekt `ReturnCount` 的实质要求）。
 *
 * ## 判据从哪来
 *
 * `ModImportBehaviorParityTest` 的固定夹具逐字节比对盘面与失败文案；资源/媒体/代码产物面各有
 * `ModImportAssetsTest` / `ModImportMediaAssetsTest` / `ModImportCodeArtifactsTest`；
 * B1 的封印点另有 `ModImportControllerTest` 的取消三态用例。
 *
 * 本文件的 catch 全是具体类型（AssetConflictException / MediaDirConflictException /
 * CodeArtifactRejectedException / IOException），搬进新文件不撞 detekt 的
 * `TooGenericExceptionCaught` 增量闸。
 */

/** 产物身份三元组：包身份、rt2 落点、相对盘上旧产物的版本关系（读点必须在落盘之前）。 */
internal class StagedPackageIdentity(
    /** 本次产物包身份（= manifest 里的值 = `built.packageId`，两者不符在 stage 前就拒收）。 */
    val packageId: String,
    /** `mods/rt2` 目录（资源/媒体/代码产物/四件套的共同落点）。 */
    val rt2Dir: File,
    /** 相对盘上同包旧产物的版本关系（[ImportVersionChange]）。 */
    val versionChange: ImportVersionChange,
)

/** 资源面：Plan 本身 + 可变告警清单（后续 ⑤⁗ 覆盖侧车、⑤″ swap 失败都会往里追加）。 */
internal class StagedAssetFace(
    val plan: ModImportAssets.Plan,
    val warnings: MutableList<String>,
)

/** 旁挂媒体面：未声明 `resources` 时为空 Plan（老包路径逐位不变、零副作用）。 */
internal class StagedMediaFace(
    val plan: ModImportMediaAssets.Plan,
    val warnings: MutableList<String>,
)

/** 三面 stage 的成果：后续 ⑤（四件套）/ ⑤″（swap）/ ⑤‴（代码产物收尾）/ 成功页都要的读数一次带齐。 */
internal class StagedFaces(
    val identity: StagedPackageIdentity,
    val asset: StagedAssetFace,
    val media: StagedMediaFace,
    /** 代码产物暂存（null = 本包没有 `code.mod`，普通口上包零副作用）。 */
    val codeArtifactPlan: ModImportCodeArtifacts.Staged?,
)

/** 三面 stage 的两种出口：三面都就绪，或整次导入已经收口（暂存面已对称回收）。 */
internal sealed interface StagingOutcome {
    class Ready(val faces: StagedFaces) : StagingOutcome
    class Short(val outcome: ModImportOutcome) : StagingOutcome
}

/** stage 入参束（`built`/`archiveZips`/`packMeta` 同来同往，拆开只是把形参表拉长）。 */
internal class StagingInput(
    /** 编译产物（两件二进制 + 报告面）：包身份与资源面都要读它。 */
    val built: CompiledModuleArtifacts,
    /** 本次选中的全部原始 zip 字节（资源面 / 媒体面 / 代码产物面的唯一来源）。 */
    val archiveZips: List<ByteArray>,
    /** 包级元数据（媒体面要读作者声明的 `resources`）。 */
    val packMeta: PackMeta,
)

/** 收集过程中写入的面（[stageAllFaces] 单出口写法要一个可写的中转，不共享给外部）。 */
private class FaceCollector {
    var identity: StagedPackageIdentity? = null
    var asset: StagedAssetFace? = null
    var media: StagedMediaFace? = null
    var codeArtifactPlan: ModImportCodeArtifacts.Staged? = null

    fun build(): StagedFaces = StagedFaces(
        identity = requireNotNull(identity) { "身份面未就绪" },
        asset = requireNotNull(asset) { "资源面未就绪" },
        media = requireNotNull(media) { "媒体面未就绪" },
        codeArtifactPlan = codeArtifactPlan,
    )
}

/**
 * 三面 stage 的唯一入口（[ModImportController.import] 的 ④′/④″/④‴ 段）。
 *
 * 进入时调用方已完成编译与源留档（[ModImportCompilePhase]）；本函数是**第一个动盘的非事务面**，
 * 所以封印点在这里（见类头第 3 条）。全程只有一个出口。
 */
internal fun ModImportController.stageAllFaces(
    input: StagingInput,
    copy: ModImportCopy,
    progress: ModImportProgressTracker?,
    /**
     * 取消令牌（B1 封印点用）。作为形参而不是读控制器的私有字段：`cancellation` 是私有的，
     * 放宽可见性会把「谁能封印」变成全包可见；形参化后「本链只 seal 一次」在调用点就看得到。
     */
    cancellation: ModImportCancellation?,
): StagingOutcome {
    val collector = FaceCollector()
    val failure = prepareStagingIdentity(input.built, copy, progress, cancellation, collector)
        ?: stageAssetFace(input, copy, collector)
        ?: stageMediaFace(input, collector, copy)
        ?: stageCodeFace(input, copy, collector)
    return failure?.let { StagingOutcome.Short(it) } ?: StagingOutcome.Ready(collector.build())
}

/**
 * 身份复核 + 旧版本读数 + 进入 `STAGE_ASSETS` + 封印（类头第 1–3 条，顺序不可换）。
 *
 * 返回 null = 可以开始 stage 三面；非 null = 整包拒收（此时盘上零改动，无需回收）。
 */
private fun ModImportController.prepareStagingIdentity(
    built: CompiledModuleArtifacts,
    copy: ModImportCopy,
    progress: ModImportProgressTracker?,
    cancellation: ModImportCancellation?,
    collector: FaceCollector,
): ModImportOutcome.Failed? {
    val importedDescriptor = ManifestCodec.decode(built.manifestBytes)
    val packageId = importedDescriptor.packageId
    if (packageId != built.packageId) {
        return failed(
            ModImportFailureKind.IDENTITY,
            copy.fill(copy.verifyWrittenFailedFormat, "manifest packageId=$packageId 与产物名 ${built.packageId} 不一致"),
            IllegalStateException("manifest packageId 与编码产物不一致"),
        )
    }
    val rt2Dir = File(modStore.modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
    // BU：旧版本读数必须在四件套落盘之前读（此刻旧四件套还完整）。
    collector.identity = StagedPackageIdentity(
        packageId = packageId,
        rt2Dir = rt2Dir,
        versionChange = versionChangeOf(
            installedManifestOf(rt2Dir, packageId)?.version,
            importedDescriptor.version,
        ),
    )
    progress?.enter(ModImportStage.STAGE_ASSETS, STAGE_ASSET_FACES)
    // B1 封印边界：本链全程唯一一次 seal（见类头第 3 条）。
    cancellation?.seal()
    return null
}

/**
 * ④′ 资源面（Lane BH）：重挂 `"<来源目录名>.assets/"` 条目到本包。
 *
 * 失败只可能是跨来源同名冲突 ⇒ 整包拒导（文案已点名冲突条目）。此时本面还没建出暂存树，
 * 无需回收；已建出的部分由 [ModImportAssets.stageSafely] 自己清。
 */
private fun ModImportController.stageAssetFace(
    input: StagingInput,
    copy: ModImportCopy,
    collector: FaceCollector,
): ModImportOutcome.Failed? {
    val identity = requireNotNull(collector.identity)
    return try {
        val plan = ModImportAssets.stageSafely(input.archiveZips, identity.packageId, identity.rt2Dir, copy)
        collector.asset = StagedAssetFace(plan, ArrayList(plan.warnings))
        null
    } catch (e: ModImportAssets.AssetConflictException) {
        failed(ModImportFailureKind.STORAGE, e.message ?: copy.unknownStorageError, e)
    }
}

/**
 * ④″ 旁挂媒体资源面（ADR-014 S4）：与 `.assets` 同相位扫描、同口径 tmp→swap。
 *
 * 跨包同名 `<dir>` ⇒ 整包拒导；**资源面暂存树必须随失败回收**（类头第 4 条）。
 */
private fun ModImportController.stageMediaFace(
    input: StagingInput,
    collector: FaceCollector,
    copy: ModImportCopy,
): ModImportOutcome.Failed? {
    val identity = requireNotNull(collector.identity)
    return try {
        val plan = ModImportMediaAssets.stageSafely(
            input.archiveZips,
            ModImportMediaAssets.MediaTarget(identity.packageId, input.packMeta.resources, gameRoot, identity.rt2Dir),
            copy,
        )
        collector.media = StagedMediaFace(plan, ArrayList(plan.warnings))
        null
    } catch (e: ModImportMediaAssets.MediaDirConflictException) {
        collector.asset?.plan?.staged?.discard()
        failed(ModImportFailureKind.STORAGE, e.message ?: copy.unknownStorageError, e)
    }
}

/**
 * ④‴ 代码产物面（ADR-013 D1）：与资源面同相位 stage，只校验 + 系统临时目录暂存。
 *
 * 包内没有 `code.mod` ⇒ null（普通口上包零副作用）。有该条目 = 作者声明本包带编译好的运行包
 * ⇒ fail-closed on presence：任何校验失败都让整包拒导，不许「补丁装上、代码静默丢掉」。
 * 两种异常都要把资源面与媒体面的暂存树回收（类头第 4 条）。
 */
private fun ModImportController.stageCodeFace(
    input: StagingInput,
    copy: ModImportCopy,
    collector: FaceCollector,
): ModImportOutcome.Failed? {
    val identity = requireNotNull(collector.identity)
    return try {
        // 运行期身份 = 作者在 eratw-pack.json 声明的包名；未声明/未采信 ⇒ stage 内部回退内层
        // manifest.json 的 packageId。磁盘命名空间身份（built.packageId）只用于落盘地址。
        collector.codeArtifactPlan = ModImportCodeArtifacts.stage(
            input.archiveZips,
            input.built.packageId,
            rawPackMetaPackageId(input.archiveZips),
        )
        null
    } catch (e: CodeArtifactRejectedException) {
        collector.asset?.plan?.staged?.discard()
        collector.media?.plan?.staged?.discard()
        failed(e.kind, copy.fill(copy.codeArtifactStageFailedFormat, failureDetailText(e)), e)
    } catch (e: IOException) {
        collector.asset?.plan?.staged?.discard()
        collector.media?.plan?.staged?.discard()
        failed(ModImportFailureKind.STORAGE, copy.fill(copy.codeArtifactStageFailedFormat, failureDetailText(e)), e)
    }
}
