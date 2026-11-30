package com.eratw.port.android

import com.eratw.port.core.save.SaveDiagnostics
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 产物落盘事务的崩溃日志（A-2）：让「进程在换名中途被杀」在下次启动时**可判定**。
 *
 * ## 为什么需要它
 *
 * [ModArtifactTransaction] 的二阶段提交只保证「进程活着时」全有或全无：回滚代码写在
 * `runCatching` 里（`ModArtifactTransaction.kt:119`/`:140`），进程一死这些分支根本不执行。
 * 崩溃窗口里盘面会停在三种撕裂态：
 *
 * 1. **备份后未切换**：旧件已改名成 `<member>.<nano>.bak`，正式名缺失 ⇒ 缺容器 = 启动砖化；
 * 2. **切换中**：部分正式名已是新件、部分仍是旧件（或缺失），新旧混合；
 * 3. **切换完未清备份**：正式名全新且完整，但 `.bak` 永不回收（无 COMMIT 标记无人敢删）。
 *
 * journal 把「这次提交打算写哪几件、旧件搬去了哪个备份名、有没有旧件」在**任何 rename 之前**
 * 落到盘上；崩溃后 [replayPending] 只看盘面 + journal 就能判定该回滚还是该前滚，不依赖内存态。
 *
 * ## 状态语义（与 [SaveTransaction] 的 PREPARED / COMMITTED 同构，不共用实现）
 *
 * - `BEGIN`：已声明成员与备份名，**尚未开始任何 rename**。崩溃 ⇒ 回滚到完整旧版。
 *   回滚是安全的：旧件要么还在正式名（备份未做）、要么在 `.bak`（备份已做），两者必居其一，
 *   故回滚后一定是**完整**旧版，不会出现「缺件的旧版」。
 * - `COMMIT`：全部换名已完成。崩溃 ⇒ 前滚（删 `.bak` / `.tmp`，正式名保留）。
 *
 * 写序固定为：写 BEGIN（fsync）→ 搬备份 → 逐件换名 → 写 COMMIT（fsync）→ 删备份 → 删 journal。
 * 因此**盘上存在 journal 就意味着这次提交没有收口**，收口路径（成功 / 失败）都必须删掉它。
 *
 * ## 为什么 BEGIN 崩溃只回滚不回前滚
 *
 * 「切换完但 COMMIT 还没写」这个窗口里，新件可能已经全齐。此时若前滚，判据无法区分
 * 「全齐」与「差一件」——两者的盘面在没有 COMMIT 的情况下不可分辨（新包尤其如此：旧件本就不存在，
 * 少一件与全齐的差别只在文件名表里）。回滚则只需看 `.bak` 是否在场，判据封闭。代价是白做一次
 * 提交，收益是**任何** BEGIN 残留都收敛到完整旧版，不会产出半成品。
 *
 * ## 命名与归属
 *
 * journal 名 = `.modtx-<成员名集合 sha256 前 16 位>.journal`：点前缀 + 非 `kojo-` 前缀 ⇒ 既不被
 * [ModPackageInventory.membersOf] 当包成员，也不被残留面误认。按成员名集合取哈希是为了让
 * **不同包**的并发提交各用各的 journal（同一包重复提交本来就该被串行化，那属另一条缺陷面）。
 */
object ModArtifactJournal {

    /** 提交状态：`BEGIN` = 尚未 rename（崩溃回滚）；`COMMIT` = 全部换名完成（崩溃前滚）。 */
    const val STATE_BEGIN: String = "BEGIN"

    /** 提交状态：全部换名完成，只差清理。 */
    const val STATE_COMMIT: String = "COMMIT"

    /** journal 文件名前缀（残留 GC 靠它判「本目录还有未收口的事务」）。 */
    const val JOURNAL_PREFIX: String = ".modtx-"

    private const val JOURNAL_SUFFIX: String = ".journal"
    private const val STAGING_SUFFIX: String = ".staging"
    private const val DIAG_TAG: String = "MOD_TX"
    /** 指纹取前几个字节：8 B = 16 位十六进制，碰撞概率与「同目录并发事务」这个量级相称。 */
    private const val HASH_BYTES: Int = 8

    /**
     * 一件成员在 journal 里的登记项。
     *
     * @property target 正式名（同 [ArtifactPiece.name]，不含路径）
     * @property backup 崩溃前旧件会搬去的备份名；恒有值，便于回滚时定点找
     * @property hadOld 声明时正式名是否已存在。**判据的关键一位**：false 表示这是新件，
     *   回滚时必须摘掉（而不是「备份不在就保留」）
     */
    class Entry(val target: String, val backup: String, val hadOld: Boolean)

    /** 一份 journal：状态 + 逐成员登记项（顺序 = 提交写序）。 */
    class Record(val state: String, val entries: List<Entry>)

    /** 目录里是否还有未收口的事务日志（残留 GC 据此对本类残留整体保守保留）。 */
    fun hasPending(dir: File): Boolean = dir.isDirectory && dir.listFiles().orEmpty().any { isJournalName(it.name) }

    /** 文件名是否本对象的 journal（点前缀 + `.journal` 后缀；残留 GC 与回放共用同一判据）。 */
    internal fun isJournalName(name: String): Boolean =
        name.startsWith(JOURNAL_PREFIX) && name.endsWith(JOURNAL_SUFFIX)

    /** 本次提交对应的 journal 文件（名字由成员名集合决定，同一批成员恒同名）。 */
    fun journalFileFor(dir: File, memberNames: List<String>): File =
        File(dir, JOURNAL_PREFIX + fingerprint(memberNames) + JOURNAL_SUFFIX)

    /** 成员名集合 → 16 位十六进制指纹；排序后再哈希，与调用方给的顺序无关。 */
    private fun fingerprint(memberNames: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (name in memberNames.sorted()) {
            digest.update(name.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().take(HASH_BYTES).joinToString("") { byte -> "%02x".format(byte) }
    }

    /**
     * 原子写 journal：先写 `<journal>.staging` 并 fsync，再换名到正式名。
     *
     * 换名而不是原地截断，是为了让「journal 要么不在、要么完整」成立——撕裂的 journal 会让
     * 回滚/前滚判定失去依据。fsync 必须在换名之前：断电后目录项可能还在、内容却是空的。
     */
    fun write(dir: File, record: Record): File {
        val journal = journalFileFor(dir, record.entries.map { it.target })
        val staging = File(dir, journal.name + STAGING_SUFFIX)
        val failure = runCatching {
            FileOutputStream(staging).use { out ->
                out.write(encodeJournal(record))
                out.flush()
                out.fd.sync()
            }
        }.exceptionOrNull()
        if (failure != null) {
            runCatching { staging.delete() }
            throw java.io.IOException("journal 写入失败：" + journal.name, failure)
        }
        val moved = staging.renameTo(journal) || runCatching {
            Files.move(
                staging.toPath(),
                journal.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.isSuccess
        if (!moved) {
            runCatching { staging.delete() }
            throw java.io.IOException("journal 换名失败：" + journal.name)
        }
        return journal
    }

    /** 收口后删除 journal（成功 / 失败两条路径都必须走到这里）。 */
    fun delete(journal: File) {
        runCatching { journal.delete() }
    }

    /**
     * 回放本目录所有未收口的事务，返回**成功收口**的事务数。**启动 GC 之前**调用。
     *
     * 全程不抛：这是崩溃恢复路径，再抛只会把「盘面没收拾干净」变成「启动崩了」，而
     * `ModPackageInventory.gcOrphans` 的调用点也没有 try 包着它。
     *
     * **幂等（重入安全）**：每份 journal 的回滚/前滚都只依赖盘面当前状态（见 [rollBack]），
     * 且 journal 只在动作全部做完之后才删。因此「回放做到一半被杀 / 抛异常」时 journal 仍在盘上，
     * 下次启动从同一盘面重跑会收敛到同一结论；已搬回的件不会被重复搬动。
     *
     * 单份 journal 的失败不影响其余 journal：逐份独立 try，失败那份保留 journal 留待下次重试。
     *
     * @param move 单文件换名原语（单测注入用），生产 = [ModArtifactTransaction.moveIntoPlace]
     */
    fun replayPending(dir: File, move: (File, File) -> Unit = ModArtifactTransaction::moveIntoPlace): Int {
        if (!dir.isDirectory) return 0
        val journals = dir.listFiles().orEmpty()
            .filter { it.isFile && isJournalName(it.name) }
            .sortedBy { it.name }
        var resolved = 0
        for (journal in journals) {
            val record = runCatching { decodeJournal(journal.readBytes()) }.getOrNull()
            if (record == null) {
                // journal 恒在任何 rename 之前写出 ⇒ 不可解析等价于「从未开始提交」，盘面零改动。
                // 直接删掉而不是隔离：留着会让本目录的残留 GC 永久保守保留（hasPending 恒真）。
                SaveDiagnostics.note(DIAG_TAG, journal.name, "事务日志不可解析，按「未开始提交」处置（盘面零改动）")
                delete(journal)
                continue
            }
            // 单份失败（含注入异常 / 真实 IO 失败）只跳过这一份，journal 留着下次重试。
            val ok = runCatching {
                if (record.state != STATE_COMMIT) rollBack(dir, record, move) else rollForward(dir, record)
            }.onFailure { failure ->
                SaveDiagnostics.report(
                    DIAG_TAG,
                    journal.name,
                    "replay",
                    failure,
                    "回放未完成，journal 保留待下次启动重试（已完成的件不会重复搬动）",
                )
            }.isSuccess
            if (ok) {
                delete(journal)
                resolved++
            }
        }
        return resolved
    }

    /**
     * BEGIN 残留：把每件恢复到「提交前」的样子（旧件回正式名，新件摘掉，tmp 清掉）。
     *
     * **重入安全（幂等）**：每一步都只依赖盘面当前状态，不看「上次做到哪」：
     * - `hadOld && backup 在场` ⇒ 摘新件、搬回旧件（这一步重复执行结果相同）；
     * - `hadOld && backup 不在场` ⇒ 旧件要么还没搬、要么已搬回，两种情况下正式名都是旧件，一律不动；
     * - `!hadOld` ⇒ 新件本就不该存在，删掉（删不存在的文件是空操作）。
     *
     * 因此「回放到一半再被杀」时，下次启动从同一盘面重跑会收敛到**同一结论**，不会越跑越乱。
     *
     * **失败必须上抛**（交给 [replayPending] 保留 journal）：搬回旧件失败时若吞掉错误，
     * 整份会被误判为已收口、journal 被删，旧件就永久丢了——这正是「可恢复」变「真丢版」的那一步。
     */
    private fun rollBack(dir: File, record: Record, move: (File, File) -> Unit) {
        for (entry in record.entries) {
            val target = File(dir, entry.target)
            val backup = File(dir, entry.backup)
            when {
                // 旧件已搬走 ⇒ 摘掉可能已切上去的新件，再把旧件搬回。
                entry.hadOld && backup.exists() -> {
                    deleteOrThrow(target, "回滚无法摘掉已切上去的新件")
                    move(backup, target)
                }
                // 旧件还没搬 / 已搬回 ⇒ 正式名仍是旧件，原样保留（一个字节都不动）。
                entry.hadOld -> Unit
                // 新件：旧版里本就不该有它，摘掉才是「回到提交前」。
                else -> deleteOrThrow(target, "回滚无法摘掉新件")
            }
            discardJournalTemps(dir, entry.target)
        }
        SaveDiagnostics.note(DIAG_TAG, journalLabel(record), rollBackDetail(record))
    }

    /** 删文件；不存在算成功（幂等），存在却删不掉必须抛——留着它会让下次重入看到混合态。 */
    private fun deleteOrThrow(file: File, message: String) {
        if (file.exists() && !file.delete()) {
            throw java.io.IOException(message + "：" + file.name)
        }
    }
}

/**
 * COMMIT 残留：正式名已是完整新版，只补做清理（删备份与 tmp）。
 *
 * 同样重入安全：删不存在的备份是空操作，暂存件清理只碰在场 tmp。
 * 不接换名原语——前滚只需要「删」，任何换名都是多余的写动作。
 *
 * 放文件级而不是对象成员：理由同 [journalLabel]（对象函数数已顶 detekt `TooManyFunctions` 阈值）。
 */
private fun rollForward(dir: File, record: ModArtifactJournal.Record) {
    for (entry in record.entries) {
        runCatching { File(dir, entry.backup).delete() }
        discardJournalTemps(dir, entry.target)
    }
    SaveDiagnostics.note("MOD_TX", journalLabel(record), rollForwardDetail(record))
}

/** 清掉某正式名对应的暂存件（`<target>.<数字>.tmp`；序号非数字的不碰，与 GC 同口径）。 */
private fun discardJournalTemps(dir: File, targetName: String) {
    val prefix = targetName + "."
    dir.listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".tmp") }
        .filter { candidate -> candidate.name.removePrefix(prefix).removeSuffix(".tmp").all { it.isDigit() } }
        .forEach { temp -> runCatching { temp.delete() } }
}

/** 诊断行的「路径」列：逐件正式名，让取证面能直接对上是哪几件。 */
private fun journalLabel(record: ModArtifactJournal.Record): String =
    record.entries.joinToString(",") { it.target }

/**
 * 回滚诊断文案：必须能让事后排查回答三个问题 —— 哪几件、什么状态、恢复成了什么。
 *
 * 新包（全部 `hadOld=false`）要**明确说出「等于包不存在」**：玩家那次导入白做了，
 * 盘上从「没有这个包」到「还是没有这个包」，不写清楚下次报「包怎么没了」就无从查起。
 */
private fun rollBackDetail(record: ModArtifactJournal.Record): String {
    val allNew = record.entries.none { it.hadOld }
    val shape = if (allNew) {
        "新包（提交前无旧件）⇒ 回滚后等于包不存在"
    } else {
        "旧件已搬回正式名（盘面 = 完整旧版）"
    }
    return "崩溃回滚完成（journal=${record.state}）：${record.entries.size} 件恢复到提交前，$shape"
}

/** 前滚诊断文案：说清是「保留新版并清备份」，与回滚的「恢复旧版」在日志面可区分。 */
private fun rollForwardDetail(record: ModArtifactJournal.Record): String =
    "崩溃前滚完成（journal=${record.state}）：${record.entries.size} 件保留新版并清掉备份"
