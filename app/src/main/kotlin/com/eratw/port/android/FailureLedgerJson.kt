package com.eratw.port.android

/**
 * 失败台账行的 JSON 编解码（文件级；写侧与读侧同一对象，禁口径漂移）。
 *
 * 形状冻结为八键扁平对象：kind / stage / packageName / batchId / version / message
 * 六键字符串（batchId 空串 = null），elapsedMs / atMs 两个 long 裸数字。decode 拒绝重复键、
 * 缺键、多余键与非数字裸 token——宁判坏行跳过，不猜写侧意思。字符串转义照 JSON 最小集。
 *
 * 与 MarketImportsLedger.LedgerJson 同构但字段形状不同，故各持一份（不是重复判据，是两张
 * 独立台账的编解码）。解析函数全部单出口（detekt ReturnCount ≤ 2）。
 */
internal object FailureLedgerJson {

    private const val KIND_KEY = "kind"
    private const val STAGE_KEY = "stage"
    private const val PACKAGE_KEY = "packageName"
    private const val BATCH_KEY = "batchId"
    private const val ELAPSED_KEY = "elapsedMs"
    private const val AT_KEY = "atMs"
    private const val VERSION_KEY = "version"
    private const val MESSAGE_KEY = "message"

    private const val FIELD_COUNT = 8
    private const val NULL_BATCH = ""

    /** 编码一行（不含行尾换行）。字段序固定，读侧不限序。 */
    fun encode(entry: ModFailureEntry): String = buildString {
        append('{')
        append('"').append(KIND_KEY).append("\":").append(quoted(entry.kind)).append(',')
        append('"').append(STAGE_KEY).append("\":").append(quoted(entry.stage)).append(',')
        append('"').append(PACKAGE_KEY).append("\":").append(quoted(entry.packageName)).append(',')
        append('"').append(BATCH_KEY).append("\":").append(quoted(entry.batchId ?: NULL_BATCH)).append(',')
        append('"').append(ELAPSED_KEY).append("\":").append(entry.elapsedMs).append(',')
        append('"').append(AT_KEY).append("\":").append(entry.atMs).append(',')
        append('"').append(VERSION_KEY).append("\":").append(quoted(entry.version)).append(',')
        append('"').append(MESSAGE_KEY).append("\":").append(quoted(entry.message))
        append('}')
    }

    /** 解码一行；空行 / 坏行 / 缺键 / 多键 / 形态破坏 = null（调用方整行跳过）。单出口。 */
    fun decodeOrNull(line: String): ModFailureEntry? {
        val text = line.trim()
        var result: ModFailureEntry? = null
        if (text.startsWith("{") && text.endsWith("}")) {
            val fields = parseFields(text.substring(1, text.length - 1))
            if (fields != null && fields.size == FIELD_COUNT && ALL_KEYS.all(fields::containsKey)) {
                val elapsed = fields[ELAPSED_KEY]?.toLongOrNull()
                val at = fields[AT_KEY]?.toLongOrNull()
                if (elapsed != null && at != null) {
                    result = ModFailureEntry(
                        kind = fields.getValue(KIND_KEY),
                        stage = fields.getValue(STAGE_KEY),
                        packageName = fields.getValue(PACKAGE_KEY),
                        batchId = fields.getValue(BATCH_KEY).takeIf { it.isNotEmpty() },
                        elapsedMs = elapsed,
                        atMs = at,
                        version = fields.getValue(VERSION_KEY),
                        message = fields.getValue(MESSAGE_KEY),
                    )
                }
            }
        }
        return result
    }

    /** 解析对象体里的 key:value 对；重复键 / 键值形态破坏 = null。单出口、低嵌套。 */
    private fun parseFields(body: String): Map<String, String>? {
        val fields = HashMap<String, String>(FIELD_COUNT * 2)
        var i = 0
        var broken = false
        while (i < body.length && !broken) {
            val parsed = parseOneField(body, i)
            if (parsed == null || fields.put(parsed.first, parsed.second.value) != null) {
                broken = true
            } else {
                i = parsed.second.next
                if (i < body.length && body[i] != ',') broken = true else i++
            }
        }
        return if (broken) null else fields
    }

    /** 一个 key:value 字段的解析结果：键、值、下一位置。 */
    private data class FieldValue(val value: String, val next: Int)

    /** 从 start 解析一个 key:value 对；形态破坏 = null。 */
    private fun parseOneField(body: String, start: Int): Pair<String, FieldValue>? {
        val key = if (body[start] == '"') scanString(body, start) else null
        val value = key?.let { k ->
            val i = k.second
            if (i < body.length && body[i] == ':') parseValueAt(body, i + 1) else null
        }
        return if (key != null && value != null) key.first to value else null
    }

    /** 在 start 处读一个 value（字符串或裸数字）。 */
    private fun parseValueAt(body: String, start: Int): FieldValue? {
        val scanned = if (start < body.length && body[start] == '"') {
            scanString(body, start)
        } else {
            scanBareNumber(body, start)
        }
        return scanned?.let { FieldValue(it.first, it.second) }
    }

    /** 从 start 起扫一个 JSON 字符串字面量；返回（值，下一位置）。未闭合 / 非法转义 = null。单出口。 */
    private fun scanString(text: String, start: Int): Pair<String, Int>? {
        var i = start + 1
        val out = StringBuilder()
        var result: Pair<String, Int>? = null
        var broken = false
        while (i < text.length && !broken) {
            when (val c = text[i]) {
                '"' -> {
                    result = out.toString() to (i + 1)
                    break
                }
                '\\' -> {
                    val consumed = appendEscape(text, i, out)
                    if (consumed == null) broken = true else i += consumed
                }
                else -> {
                    if (c.code < CONTROL_CHAR_LIMIT) broken = true else { out.append(c); i++ }
                }
            }
        }
        return result
    }

    /** 处理 start 处的反斜杠转义，写入 out；返回消费长度，非法转义 = null。单出口。 */
    private fun appendEscape(text: String, start: Int, out: StringBuilder): Int? {
        val esc = text.getOrNull(start + 1)
        var consumed: Int? = null
        when (esc) {
            '"' -> { out.append('"'); consumed = 2 }
            '\\' -> { out.append('\\'); consumed = 2 }
            '/' -> { out.append('/'); consumed = 2 }
            'b' -> { out.append('\b'); consumed = 2 }
            'f' -> { out.append('\u000C'); consumed = 2 }
            'n' -> { out.append('\n'); consumed = 2 }
            'r' -> { out.append('\r'); consumed = 2 }
            't' -> { out.append('\t'); consumed = 2 }
            'u' -> {
                if (start + UNICODE_ESCAPE_LENGTH <= text.length) {
                    val code = text.substring(start + 2, start + UNICODE_ESCAPE_LENGTH)
                        .toIntOrNull(HEX_RADIX)
                    if (code != null) { out.append(code.toChar()); consumed = UNICODE_ESCAPE_LENGTH }
                }
            }
        }
        return consumed
    }

    /** 从 start 起扫一个裸数字 token（到逗号或对象尾）；非数字形状 = null。单出口。 */
    private fun scanBareNumber(text: String, start: Int): Pair<String, Int>? {
        var i = start
        while (i < text.length && text[i] != ',') i++
        val raw = text.substring(start, i).trim()
        return if (isNumberShape(raw)) raw to i else null
    }

    private fun isNumberShape(raw: String): Boolean =
        raw.isNotEmpty() && raw.all { it in NUMBER_SHAPE_CHARS } &&
            raw.first().isDigit() && raw.any { it.isDigit() }

    /** JSON 字符串字面量编码（最小转义集；控制字符走四位十六进制转义）。 */
    private fun quoted(raw: String): String = buildString(raw.length + 2) {
        append('"')
        for (c in raw) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else ->
                if (c.code < CONTROL_CHAR_LIMIT) {
                    append("\\u").append(c.code.toString(HEX_RADIX).padStart(HEX_PAD_WIDTH, '0'))
                } else {
                    append(c)
                }
        }
        append('"')
    }

    private const val NUMBER_SHAPE_CHARS = "0123456789.eE+-"
    private const val CONTROL_CHAR_LIMIT = 0x20
    private const val UNICODE_ESCAPE_LENGTH = 6
    private const val HEX_PAD_WIDTH = 4
    private const val HEX_RADIX = 16
    private val ALL_KEYS = listOf(
        KIND_KEY, STAGE_KEY, PACKAGE_KEY, BATCH_KEY, ELAPSED_KEY, AT_KEY, VERSION_KEY, MESSAGE_KEY,
    )
}
