package com.eratw.port.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 一条导入失败记录（B5 失败台账，设计见 docs/agent/RECON-B5-FAILURE-LEDGER.md）。
 *
 * 键不覆盖：每次失败都是独立事件，append 序即时间序；[batchId] 非 null 表示 batch 里的一项，
 * 同批多行共享该 id（定位全部失败项，不只首个）。[message] 是失败全文（不截断，I7 可定位）。
 */
data class ModFailureEntry(
    val kind: String,
    val stage: String,
    val packageName: String,
    val batchId: String?,
    val elapsedMs: Long,
    val atMs: Long,
    val version: String,
    val message: String,
)

/**
 * 导入失败台账（jsonl，抄 [com.eratw.port.android.market.MarketImportsLedger] 范式）。
 *
 * 文件 = `<filesDir>/modimport/failures.jsonl`（[FILE_NAME]），一行一条 JSON 对象。写路径 =
 * append 为主、超上限整文件 compact（丢最旧、坏行自愈），走「同目录临时文件 + nio
 * REPLACE_EXISTING 原子挪」；失败路径清 tmp，台账要么旧完整版、要么新完整版，无半截文件。
 * 读路径 = 整读逐行解，坏行整行跳过、文件不存在 = 空台账。
 *
 * **容量有界**：[maxRecords] 条 / [maxBytes] 字节，任一先到即 compact 丢最旧（见§3.1 设计）。
 * **并发单写者**：`record()` 全程 `synchronized(lock)`，导入线程与市场桥线程串行写同一文件。
 *
 * 纯 JVM（java.io / java.nio.file），禁 Android API；本类自身不吞 IOException，由调用方
 * 按旁路语义处理（写失败只 WARN，不覆盖玩家失败面）。
 *
 * @param file 台账文件本体（生产 = `<filesDir>/modimport/failures.jsonl`；测试随临时目录给）。
 * @param maxRecords 条数上限（生产缺省 [DEFAULT_MAX_RECORDS]，测试可调小）。
 * @param maxBytes 字节上限（生产缺省 [DEFAULT_MAX_BYTES]，测试可调小）。
 */
class ModFailureLedger(
    private val file: File,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    private val lock = Any()

    /** 全部可解析记录（append 序；最旧在前）。 */
    fun all(): List<ModFailureEntry> = readAll()

    /** 最近 [limit] 条，最新在前（回看入口用）。 */
    fun recent(limit: Int): List<ModFailureEntry> = readAll().asReversed().take(limit)

    /**
     * 记一条失败。单写者串行：append 或（超上限时）compact 丢最旧，二者都保证
     * 「正常返回 = 记录已在盘上且台账合规」。
     *
     * @throws IOException 目录建不出 / 追加失败 / compact 失败（消息点名文件）。
     */
    fun record(entry: ModFailureEntry) = synchronized(lock) {
        val records = readAll()
        val grown = records + entry
        if (needsCompact(grown)) compact(grown) else appendLine(entry)
    }

    /** 是否超条数或字节上限（字节按编码后逐行长度累加，含换行）。 */
    private fun needsCompact(records: List<ModFailureEntry>): Boolean {
        if (records.size > maxRecords) return true
        var bytes = 0L
        var overBytes = false
        for (entry in records) {
            bytes += FailureLedgerJson.encode(entry).length.toLong() + 1L
            if (bytes > maxBytes) {
                overBytes = true
                break
            }
        }
        return overBytes
    }

    /** 整文件重写：按 append 序丢最旧直到条数与字节都合规。 */
    private fun compact(records: List<ModFailureEntry>) {
        val kept = ArrayList<ModFailureEntry>(records.size)
        var bytes = 0L
        for (entry in records.asReversed()) {
            val lineBytes = FailureLedgerJson.encode(entry).length.toLong() + 1L
            if (kept.size >= maxRecords || bytes + lineBytes > maxBytes) break
            kept += entry
            bytes += lineBytes
        }
        writeAtomically(kept.asReversed())
    }

    /** 整读 + 逐行解；坏行 / 空行整行跳过。文件不在位 = 空表。 */
    private fun readAll(): List<ModFailureEntry> {
        if (!file.isFile) return emptyList()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw IOException("失败台账读不出来：${file.path}（${e.message}）", e)
        }
        return text.lineSequence().mapNotNull(FailureLedgerJson::decodeOrNull).toList()
    }

    /** 追加一行（主写路径；父目录就地建齐）。 */
    private fun appendLine(entry: ModFailureEntry) {
        ensureParent()
        try {
            file.appendText(FailureLedgerJson.encode(entry) + "\n", Charsets.UTF_8)
        } catch (e: IOException) {
            throw IOException("失败台账写不进去：${file.path}（${e.message}）", e)
        }
    }

    /** 整文件原子重写（tmp + nio REPLACE_EXISTING；失败清 tmp 保持旧完整版）。 */
    private fun writeAtomically(records: List<ModFailureEntry>) {
        ensureParent()
        val tmp = File(file.parentFile, file.name + "." + System.nanoTime() + TMP_SUFFIX)
        var moved = false
        try {
            tmp.writeText(
                records.joinToString(separator = "") { FailureLedgerJson.encode(it) + "\n" },
                Charsets.UTF_8,
            )
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            moved = true
        } catch (e: IOException) {
            throw IOException("失败台账 compact 重写失败：${file.path}（${e.message}）", e)
        } finally {
            if (!moved) tmp.delete()
        }
    }

    private fun ensureParent() {
        val parent = file.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("无法创建失败台账目录：${parent.absolutePath}")
        }
    }

    companion object {
        const val FILE_NAME = "failures.jsonl"
        const val DEFAULT_MAX_RECORDS = 500
        const val DEFAULT_MAX_BYTES: Long = 1024L * 1024L
        private const val TMP_SUFFIX = ".tmp"
    }
}
