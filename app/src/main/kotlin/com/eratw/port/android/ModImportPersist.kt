package com.eratw.port.android

import java.io.File
import java.io.IOException

/**
 * E3-2 第 4 片（纯搬移）：导入链的**提交相位**——⑤″′ 身份台账、⑤‴ 代码产物面、⑤ 四件套提交。
 *
 * 这是 A1/A2 的核心边界，搬错的后果不是当场炸，而是「某次崩溃丢了半个包」。所以本文件除了
 * 编排没有别的职责：每个判据与补偿动作仍由原实现承担
 * （[ModPackageIdentity.record] / [ModImportCodeArtifacts.Staged.finalizeCodeArtifact] /
 * [ModArtifactTransaction.commit] / [ModCodeStore]），这里只**按原顺序**串起来。
 *
 * ## 顺序即语义（搬移时刻意保持，逐条有 `文件:行号` 对照，见交付消息）
 *
 * 1. **台账在四件套之前**（fail-closed）：`<身份>.packid` 写失败就整包拒导——它决定「这次到底
 *    算哪个包」，不能像可选侧车那样只 WARN。失败时三个暂存面必须一起回收。
 * 2. **代码产物 commit 也在四件套之前**（A1 前移）：失败 = 整包拒导，此时四件套仍是旧版。
 *    无 `code.mod` 时走反向清理旧 `.codeid`（重导去掉代码产物不留脏映射）。
 * 3. **快照严格先于 `finalizeCodeArtifact`**：`finalizeCodeArtifact` 会写新 `.codeid` 并 prune
 *    同包旧版本，四件套随后失败时必须靠这份 undo-log 把旧字节与旧 `.codeid` 原样写回，
 *    否则留下「`.codeid` 指向新地址、旧版本已被删」的坏引用。
 * 4. **四件套写序冻结**：provenance → 指纹 → manifest → 容器（RT2 MODGC 裁定 4：崩溃时 GC
 *    拿到的是「已声明源名单」，半成品判据才成立）。切换前在 staged 文件上验真。
 * 5. **失败支顺序**：三个暂存面 discard → `restoreOnFourPieceFailure`（对称恢复）→ `gcHalfBaked`
 *    （清历史崩溃残留）→ 按异常类型选 kind/文案收口。校验钩子失败 = IDENTITY，其余 IO = STORAGE。
 * 6. **成功支**：`discardAfterFourPieceSuccess`（丢弃 undo-log，本次写入生效）。
 *
 * A2 的 journal（BEGIN 在任何 rename 之前 / COMMIT 之后才删备份 / finally 删 journal）在
 * [ModArtifactTransaction.commit] 内部，本片**没有触碰**该文件——只在结构闸里钉住「提交只有
 * 一处调用」。
 *
 * ## 没搬进来的：⑤‴ 随包角色模板（chara）
 *
 * 那段带 `catch (e: Exception)`（`ModImportController.kt` 原 `:449`）。它是刻意的 fail-closed
 * 折返：任何异常都不许让「模板落了一半」的包继续落四件套；收窄异常类型就是改行为，而原样搬进
 * 新文件会被 detekt 增量闸算成**本 lane 新增**的 `TooGenericExceptionCaught`（同载体段口径）。
 * 所以它在控制器里原地不动，台账在它之前、四件套在它之后——两段仍按原序围着它调用，顺序不变。
 */

/** 提交目标：包身份 + `mods/rt2` 落点（两者同来同往，不单独出现）。 */
internal class PersistTarget(
    /** 本次产物包身份（落盘文件名前缀）。 */
    val packageId: String,
    /** `mods/rt2` 目录。 */
    val rt2Dir: File,
)

/** 四件套的四个文件名（由包身份派生一次，控制器与提交相位共用同一份，不各算一次）。 */
internal class FourPieceNames(
    val erbm: String,
    val manifest: String,
    val sources: String,
    val fingerprint: String,
)

/** 四件套的内容与换名缝（[fourPieceMove] 是 A1 负控注入点，生产恒 null）。 */
internal class FourPiecePayload(
    val names: FourPieceNames,
    /** provenance 字节（`.sources`：留档源名单，载体形态 = 空名单）。 */
    val sourcesBytes: ByteArray,
    /** 内容指纹字节（`.sources.sha256` 之外的 `<pkg>.sha256` 面）。 */
    val fingerprintBytes: ByteArray,
    /** 四件套提交的换名原语缝；null = 走 [ModArtifactTransaction.commit] 的默认换名。 */
    val fourPieceMove: ((File, File) -> Unit)? = null,
)

/** 提交相位的两种出口：四件套已提交，或整次导入已经收口（暂存面与代码产物面已对称处理）。 */
/** 提交相位的入参束：产物 + 落点 + 四件套载荷 + 三面暂存（同来同往，拆开只是把形参表拉长）。 */
internal class PersistCommitInput(
    val built: CompiledModuleArtifacts,
    val target: PersistTarget,
    val payload: FourPiecePayload,
    val faces: StagedFaces,
)
internal sealed interface PersistOutcome {
    class Committed : PersistOutcome
    class Short(val outcome: ModImportOutcome) : PersistOutcome
}

/** 台账写失败 / 代码产物 commit 失败的收口（返回 null = 可以提交四件套）。 */
private typealias PersistFailure = ModImportOutcome.Failed

/**
 * ⑤″′ 身份台账（C1，fail-closed，四件套提交之前）。
 *
 * `mods/rt2/<身份>.packid` = 作者自述包名：下一次同作者包重导（哪怕源文件名改了）据此落回本
 * 身份，而不是派生第二个包。失败分支此时盘上尚无本次四件套（仍是旧版），三个暂存面必须一起
 * 回收；写出的台账只是「作者包名 → 本身份」映射，包没落成时由启动器 GC 按半成品清理。
 */
internal fun ModImportController.recordIdentityLedger(
    target: PersistTarget,
    declaredPackageId: String?,
    faces: StagedFaces,
    copy: ModImportCopy,
): PersistFailure? =
    try {
        ModPackageIdentity.record(target.rt2Dir, target.packageId, declaredPackageId)
        null
    } catch (e: IOException) {
        faces.asset.plan.staged?.discard()
        faces.media.plan.staged?.discard()
        faces.codeArtifactPlan?.discard()
        failed(ModImportFailureKind.STORAGE, copy.fill(copy.artifactSaveFailedFormat, failureDetailText(e)), e)
    }

/**
 * ⑤‴ 代码产物面 + ⑤ 四件套提交（含失败补偿）。
 *
 * 五步严格按类头 2–6 的顺序执行；任一步失败即收口，且收口前已把「本次动过的非事务面」恢复/回收。
 * 之所以整段搬在一起：A1 的对称性只有在**同一处**能看到 `snapshot → finalize → commit → restore`
 * 四个动作时才可复核，拆成两个文件就又要靠 grep 拼回来。
 */
internal fun ModImportController.commitFourPiece(
    input: PersistCommitInput,
    copy: ModImportCopy,
    progress: ModImportProgressTracker?,
): PersistFailure? {
    // A1 undo-log：快照必须在 finalize 之前（类头第 3 条）。
    val codeFace = snapshotCodeFace(input.target.rt2Dir, input.target.packageId)
    val codeFailure = input.faces.codeArtifactPlan.finalizeCodeArtifact(
        input.target.rt2Dir,
        input.target.packageId,
        copy,
        input.faces.asset.plan,
        input.faces.media.plan,
    )
    return codeFailure ?: runFourPieceCommit(input, copy, progress, codeFace)
}

/**
 * 四件一次提交（写序冻结，类头第 4 条）+ 失败补偿（第 5 条）+ 成功收尾（第 6 条）。
 *
 * 用 `runCatching` 而不是 try/catch：这里要的是「任何异常都当提交失败处理」的既有语义
 * （commit 内部已把异常收敛成回滚，外面再兜一层是原实现就有的），且不能收窄成具体类型——
 * 收窄会把意外的 RuntimeException 从「失败面」变成「向上抛」，那是改行为。
 */
private fun ModImportController.runFourPieceCommit(
    input: PersistCommitInput,
    copy: ModImportCopy,
    progress: ModImportProgressTracker?,
    codeFace: CodeFaceSnapshot?,
): PersistFailure? {
    progress?.enter(ModImportStage.WRITE)
    progress?.enter(ModImportStage.VERIFY)
    val names = input.payload.names
    // 四个名字各自取出（不直接 `names.x`）：写序断言按 `ArtifactPiece(<name>,` 逐件点名，
    // 保持「清单里谁在谁前面」一眼可读，也避免断言依赖属性访问的写法。
    val sourcesName = names.sources
    val fingerprintName = names.fingerprint
    val manifestName = names.manifest
    val erbmName = names.erbm
    val fourPieces = listOf(
        ArtifactPiece(sourcesName, input.payload.sourcesBytes),
        ArtifactPiece(fingerprintName, input.payload.fingerprintBytes),
        ArtifactPiece(manifestName, input.built.manifestBytes),
        ArtifactPiece(erbmName, input.built.erbmBytes),
    )
    val validateFour: (List<StagedPiece>) -> Unit = { staged ->
        ModArtifactIo.verifyStagedPackage(
            staged,
            input.built.packageId,
            input.payload.sourcesBytes,
            input.payload.fingerprintBytes,
        )
    }
    val persistFailure = runCatching {
        val move = input.payload.fourPieceMove
        if (move != null) {
            ModArtifactTransaction.commit(input.target.rt2Dir, fourPieces, validateFour, move)
        } else {
            ModArtifactTransaction.commit(input.target.rt2Dir, fourPieces, validateFour)
        }
    }.exceptionOrNull()
    if (persistFailure == null) {
        // 四件套提交成功：代码产物面保留本次写入，丢弃 undo-log 快照。
        codeFace.discardAfterFourPieceSuccess()
        return null
    }
    input.faces.asset.plan.staged?.discard()
    input.faces.media.plan.staged?.discard()
    input.faces.codeArtifactPlan?.discard()
    // A1：四件套回滚后代码产物面必须对称恢复到旧版（旧字节 + 旧 .codeid 引用自洽）。
    codeFace.restoreOnFourPieceFailure(input.target.rt2Dir, input.target.packageId)
    gcHalfBaked(input.target.rt2Dir, input.target.packageId)
    // 校验钩子失败 = 产物不可信（IDENTITY，与旧「落盘后读回」同口径）；其余 = 落盘 IO（STORAGE）。
    val identityHeld = persistFailure is ModArtifactTransaction.ValidationFailed
    val format = if (identityHeld) copy.verifyWrittenFailedFormat else copy.artifactSaveFailedFormat
    val kind = if (identityHeld) ModImportFailureKind.IDENTITY else ModImportFailureKind.STORAGE
    return failed(kind, copy.fill(format, failureDetailText(persistFailure)), persistFailure)
}
