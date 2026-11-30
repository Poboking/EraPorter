package com.eratw.port.android

/**
 * [ModArtifactJournal] 的线格式编解码（A-2）。
 *
 * 拆成文件级函数而不是对象成员，理由与 [ResidueFace] 同：`ModArtifactJournal` 的成员函数数已顶
 * detekt `TooManyFunctions` 阈值（对象内 11），再往里塞两个纯函数就会判红。
 *
 * 格式（UTF-8、LF 分行、字段以 TAB 分隔）：
 *
 * ```
 * ERATW-MODTX/1
 * BEGIN | COMMIT
 * <target>\t<backup>\t<1|0>
 * ...
 * ```
 *
 * 确定性：同一个 [ModArtifactJournal.Record] 编出的字节恒等，便于对拍与故障复现。
 */

/** 魔数 + 版本行；改了线格式必须改它，让旧 journal 直接判「不可解析」而不是被误读。 */
private const val JOURNAL_MAGIC: String = "ERATW-MODTX/1"

/** 头部行数（魔数行 + 状态行）；之后的每行是一个登记项。 */
private const val JOURNAL_HEADER_LINES: Int = 2

/** 登记项字段数：target、backup、hadOld。 */
private const val JOURNAL_ENTRY_FIELDS: Int = 3

/** 字段分隔符：TAB。成员名（`kojo-<hex>.erbm` 之类）不含 TAB，故不会被拆错。 */
private const val JOURNAL_FIELD_SEPARATOR: Char = '\t'

/** 确定性序列化：魔数行 → 状态行 → 逐成员一行（`target \t backup \t 1|0`）。 */
internal fun encodeJournal(record: ModArtifactJournal.Record): ByteArray {
    val text = buildString {
        append(JOURNAL_MAGIC).append('\n')
        append(record.state).append('\n')
        for (entry in record.entries) {
            append(entry.target).append(JOURNAL_FIELD_SEPARATOR)
            append(entry.backup).append(JOURNAL_FIELD_SEPARATOR)
            append(if (entry.hadOld) '1' else '0').append('\n')
        }
    }
    return text.toByteArray(Charsets.UTF_8)
}

/**
 * 反序列化；形态不符一律抛（调用方按「不可解析」处置）。
 *
 * 成员名不许含路径分隔符：journal 是删除依据，出现越界名说明文件被改过，宁可整份判不可解析。
 */
internal fun decodeJournal(bytes: ByteArray): ModArtifactJournal.Record {
    val lines = bytes.toString(Charsets.UTF_8).split('\n').filter { it.isNotEmpty() }
    require(lines.size >= JOURNAL_HEADER_LINES) { "journal 行数不足：${lines.size}" }
    require(lines[0] == JOURNAL_MAGIC) { "journal 魔数不符：${lines[0]}" }
    val state = lines[1]
    require(state == ModArtifactJournal.STATE_BEGIN || state == ModArtifactJournal.STATE_COMMIT) {
        "journal 状态非法：$state"
    }
    val entries = lines.drop(JOURNAL_HEADER_LINES).map { line ->
        val fields = line.split(JOURNAL_FIELD_SEPARATOR)
        require(fields.size == JOURNAL_ENTRY_FIELDS) { "journal 登记项字段数不符：$line" }
        val target = fields[0]
        val backup = fields[1]
        require(isSafeJournalName(target) && isSafeJournalName(backup)) { "journal 登记项含路径分隔符：$line" }
        require(fields[2] == "1" || fields[2] == "0") { "journal hadOld 非 0/1：$line" }
        ModArtifactJournal.Entry(target, backup, fields[2] == "1")
    }
    require(entries.isNotEmpty()) { "journal 没有任何登记项" }
    return ModArtifactJournal.Record(state, entries)
}

/** 成员名只允许纯文件名：journal 会被当成删除依据，越界名一律判不可解析。 */
private fun isSafeJournalName(name: String): Boolean =
    name.isNotEmpty() && !name.contains('/') && !name.contains('\\')
