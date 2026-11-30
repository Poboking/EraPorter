package com.eratw.port.android

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 一件待落盘产物：目标目录内的正式文件名（含扩展名）+ 完整字节。
 *
 * 只在内存里准备好完整内容再交给 [ModArtifactTransaction]，落盘段不再边算边写；
 * 这样「先在 staging 产出完整四件再原子提交」的契约才对调用方可见。
 */
class ArtifactPiece(val name: String, val bytes: ByteArray) {
    init {
        require(name.isNotEmpty()) { "产物名不能为空" }
        require(!name.contains('/') && !name.contains('\\')) { "产物名不得含路径分隔符：" + name }
    }
}

/**
 * 已 staged 的一件产物：正式名、原始字节、以及同目录临时文件（尚未换名）。
 *
 * 验证钩子拿到的就是这个形态 —— 校验读的是**即将落盘的真实字节**，而不是内存里的副本。
 */
class StagedPiece internal constructor(val piece: ArtifactPiece, val file: File) {
    val name: String get() = piece.name
    val bytes: ByteArray get() = piece.bytes
}

/**
 * 产物落盘事务：全有或全无（二阶段提交 + 回滚）。
 *
 * 为什么需要它：`mods/rt2/` 下的 `.erbm` / `.manifest` / `.sources` / `.sources.sha256` 是单向配对，
 * 一边新一边旧就是启动砖化（见 [ModChainAssembly] 头注）。此前三条写线各自写 tmp、各自 move、
 * 失败时有的删 tmp 有的不回滚，留下过「新容器 + 旧清单」的撕裂态。本对象把三件事收成一套：
 *
 * 1. **Prepare / Stage**：确保目标目录存在（必要时单点 mkdirs 兜底，避免调用方漏建目录）；
 *    每件写同目录 tmp 并 fsync；随后跑调用方的验证钩子（容器 / 清单解码验真）。任一失败立刻删全部 tmp，
 *    旧文件一个字节都不动。
 * 2. **Commit with Rollback**：先把在场旧件同目录 rename 成 `.bak-<nanoTime>`（rename 省内存，不把旧字节读进堆）；
 *    再按给定顺序原子 move 到位；中途失败立刻把已切换的新件摘掉、把旧备份搬回原位，其余 tmp 清掉后重抛首错。
 * 3. **Cleanup**：全部成功才删备份。
 *
 * **崩溃可判定（A-2）**：第 2 步的任何 rename 之前先落 [ModArtifactJournal] 的 BEGIN 记录，全部换名完成后
 * 补写 COMMIT；成功与失败两条路径都删 journal。进程被杀时回滚代码不执行，但 journal 留在盘上，
 * 下次启动由 [ModArtifactJournal.replayPending] 按盘面判定回滚（BEGIN）或前滚（COMMIT），
 * 收敛到「完整旧版」或「完整新版」，不再留半成品。
 *
 * [move] 是单测注入「第 N 件移动失败」的缝；生产一律走 [moveIntoPlace]（renameTo → ATOMIC_MOVE →
 * REPLACE_EXISTING 三级退让）。本对象不抛 [ValidationFailed] 之外的自有异常：IO 失败原样抛出，由调用方折成
 * 已有的失败形态（STORAGE / IDENTITY）。
 */
object ModArtifactTransaction {

    /**
     * 验证钩子失败：staged 已全部写齐、正式名一个字节没动，调用方据此折成「写入校验未通过」。
     *
     * 继承 [IOException] 是为了让只 catch IOException 的既有落盘段继续把校验失败算进存储类失败。
     */
    class ValidationFailed internal constructor(cause: Throwable?) : IOException(
        "staged 校验未通过：" + (cause?.message ?: cause?.let { it::class.simpleName } ?: "未知原因"),
        cause,
    )

    /**
     * 原子提交 [pieces] 全部产物到 [dir]。
     *
     * @param validate 切换前的验证钩子（在 staged tmp 上解码验真）；抛异常 = 整笔作废、零落盘
     * @param move 单文件换名原语（单测注入失败点用）
     */
    fun commit(
        dir: File,
        pieces: List<ArtifactPiece>,
        validate: ((List<StagedPiece>) -> Unit)? = null,
        move: (File, File) -> Unit = ::moveIntoPlace,
    ) {
        require(pieces.isNotEmpty()) { "没有待提交的产物" }
        // 目标目录由调用方按需建好（导入/重编各链都先 ensureArtifactDir）；这里兜底建一次，
        // 避免「目录还没建」把一次合法提交判成 STORAGE。
        check(dir.isDirectory || dir.mkdirs()) { "目标目录不存在：" + dir.path }
        val staged = stageAll(dir, pieces)
        validateStaged(staged, validate)
        // BEGIN 必须在**任何 rename 之前**落盘：崩溃后「哪些件要恢复、备份叫什么」只由这份记录决定。
        // 备份名同样在此一次性定下（不再由 backupTargets 各自取 nanoTime），否则 journal 与盘面会对不上。
        val begin = beginJournalRecord(dir, pieces)
        val journal = ModArtifactJournal.write(dir, begin)
        // journal 的删除放在 finally：成功、回滚失败、意外异常三条路径都必须收口，
        // 否则残留的 BEGIN 会让下次启动把一次已完成的提交回滚掉。
        try {
            val backups = backupTargets(dir, staged, begin.entries, move)
            switchAll(dir, staged, backups, move)
            // 全部换名完成：补写 COMMIT 才允许删备份——备份是 COMMIT 之前唯一的回滚源。
            ModArtifactJournal.write(dir, commitJournalRecord(begin))
            backups.values.forEach { backup -> runCatching { backup.delete() } }
        } finally {
            ModArtifactJournal.delete(journal)
        }
    }

    private fun stageAll(dir: File, pieces: List<ArtifactPiece>): List<StagedPiece> {
        val staged = ArrayList<StagedPiece>(pieces.size)
        for (piece in pieces) {
            val file = runCatching { stage(dir, piece) }.getOrElse { failure ->
                discard(staged.map { it.file })
                throw failure
            }
            staged.add(StagedPiece(piece, file))
        }
        return staged
    }

    private fun validateStaged(staged: List<StagedPiece>, validate: ((List<StagedPiece>) -> Unit)?) {
        if (validate == null) return
        val failure = runCatching { validate(staged) }.exceptionOrNull() ?: return
        discard(staged.map { it.file })
        throw ValidationFailed(failure)
    }

    /**
     * 阶段二上半：把在场旧件搬成同目录备份。
     *
     * 备份名由 [begin] 决定（journal 已登记），本函数只执行；任一件失败即把已搬走的旧件全部搬回原位
     * （正式名回到「一个字节没动」），再重抛。
     */
    private fun backupTargets(
        dir: File,
        staged: List<StagedPiece>,
        begin: List<ModArtifactJournal.Entry>,
        move: (File, File) -> Unit,
    ): Map<File, File> {
        val backups = LinkedHashMap<File, File>()
        for (item in staged) {
            val entry = begin.first { it.target == item.name }
            // hadOld 已在写 journal 时探过；此处仍以盘面为准（journal 与 rename 之间只隔一次写盘）。
            val target = File(dir, item.name)
            if (!target.exists()) continue
            val backup = File(dir, entry.backup)
            val failure = runCatching { move(target, backup) }.exceptionOrNull()
            if (failure != null) {
                restoreBackups(backups, move)
                discard(staged.map { it.file })
                throw IOException("备份旧产物失败：" + target.name, failure)
            }
            backups[target] = backup
        }
        return backups
    }

    /** 阶段二下半：按给定顺序换名；任一件失败即整体回滚后重抛首错。 */
    private fun switchAll(
        dir: File,
        staged: List<StagedPiece>,
        backups: Map<File, File>,
        move: (File, File) -> Unit,
    ) {
        val switched = ArrayList<File>(staged.size)
        for (item in staged) {
            val target = File(dir, item.name)
            val failure = runCatching { move(item.file, target) }.exceptionOrNull()
            if (failure == null) {
                switched.add(target)
                continue
            }
            rollback(switched, backups, move)
            discard(staged.map { it.file })
            throw IOException("替换产物失败：" + target.name, failure)
        }
    }

    /**
     * 回滚：先摘掉已切换的新件（原本不存在的新件没有备份条目 ⇒ 摘掉即删净，不留半成品），
     * 再把旧备份搬回原位。每一步都 runCatching —— 回滚自身的失败绝不能盖掉首错。
     */
    private fun rollback(switched: List<File>, backups: Map<File, File>, move: (File, File) -> Unit) {
        switched.forEach { target -> runCatching { target.delete() } }
        restoreBackups(backups, move)
    }

    private fun restoreBackups(backups: Map<File, File>, move: (File, File) -> Unit) {
        backups.forEach { (target, backup) -> runCatching { move(backup, target) } }
    }

    private fun discard(files: List<File>) {
        files.forEach { file -> runCatching { file.delete() } }
    }

    /** 写同目录 tmp 并 fsync；写失败先删半截 tmp 再抛（不留垃圾给 GC 兜）。 */
    private fun stage(dir: File, piece: ArtifactPiece): File {
        val tmp = File(dir, piece.name + "." + System.nanoTime() + ".tmp")
        val failure = runCatching {
            FileOutputStream(tmp).use { out ->
                out.write(piece.bytes)
                out.flush()
                out.fd.sync()
            }
        }.exceptionOrNull()
        if (failure == null) return tmp
        runCatching { tmp.delete() }
        throw IOException("staged 写入失败：" + piece.name, failure)
    }

    /**
     * 单文件换名：同卷 renameTo → ATOMIC_MOVE → REPLACE_EXISTING 三级退让。
     *
     * 与既有 `saveArtifact` 的 `replaceArtifactFile` 同口径，但**不先 delete 目标**：目标此刻已被搬成备份，
     * 不存在「删了新的结果旧的没搬回」的窗口。
     *
     * `internal` 而非 private：[ModArtifactJournal.replayPending] 的回滚/前滚必须用**与提交同一套**
     * 换名原语，否则崩溃恢复和正常提交可能在不同文件系统上表现不一致。
     */
    internal fun moveIntoPlace(source: File, target: File) {
        val done = source.renameTo(target) || runCatching {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.isSuccess
        if (!done) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/**
 * BEGIN 记录：逐件登记正式名、本次将用的备份名、以及提交前旧件是否在场。
 *
 * 放文件级而不是 [ModArtifactTransaction] 成员：对象函数数已顶 detekt `TooManyFunctions` 阈值，
 * 这两件是「组装 journal 记录」的纯数据动作，不属事务状态机本体。
 *
 * 备份名在此一次性定下并由 journal 记录，`backupTargets` 只执行不再取名——否则 journal 里记的
 * 备份名与盘上实际 rename 的名字会各取一次 `nanoTime` 而对不上，回滚就找不到旧件。
 */
private fun beginJournalRecord(dir: File, pieces: List<ArtifactPiece>): ModArtifactJournal.Record {
    val entries = pieces.map { piece ->
        ModArtifactJournal.Entry(
            target = piece.name,
            backup = piece.name + "." + System.nanoTime() + ".bak",
            hadOld = File(dir, piece.name).exists(),
        )
    }
    return ModArtifactJournal.Record(ModArtifactJournal.STATE_BEGIN, entries)
}

/** 同一批成员的 COMMIT 记录：成员表与备份名逐字沿用 BEGIN，只有状态变。 */
private fun commitJournalRecord(begin: ModArtifactJournal.Record): ModArtifactJournal.Record =
    ModArtifactJournal.Record(ModArtifactJournal.STATE_COMMIT, begin.entries)
