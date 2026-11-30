package com.eratw.port.android

import com.eratw.port.platform.storage.ModStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/**
 * 口上源文本的解码口：严格 UTF-8 试解，解不动回落 CP932。
 *
 * 与 core-vm 主装载链 `LogicalLineReader.decode` 同口径（严格 UTF-8 用
 * CharsetDecoder REPORT 模式，失败回落 windows-31j）；语义权威是原版
 * `EncodingHandler.cs:37-40`（无 BOM 时严格 UTF-8 探测、失败回退 CP932）。
 * core-vm 那份实现是 private 且 core 车道不归本路所有，故此处按同口径持有
 * 一份小实现（KDoc 对账，禁两边口径漂移——改解码规则须同步两处）。
 *
 * 社区口上文件几乎全是 Shift-JIS（CP932）编码：无条件按 UTF-8 解会把整份源变成
 * 乱码、编译全线爆炸（「导入口上包没有一个能成功」的主因）。
 *
 * CP932 用 `windows-31j`（JDK 的 CP932 等价名），缺字符集时退 `Shift_JIS` 近似——
 * 与 platform 层 MacroFile 的 charset 先例同款（platform/.../input/MacroFile.kt:60-62）。
 * JDK 裸 `Shift_JIS` 缺 NEC/IBM 扩展区（0x8740 ⇒ U+FFFD、0x815C ⇒ U+2014），
 * windows-31j 才是 CP932（0x8740 ⇒ U+2460、0x815C ⇒ U+2015）。
 *
 * BOM 分支（ERA-W4 收口，原 TODO(verify) 现位见 git 历史）：UTF-16/32 BOM 源按
 * BOM 直接解——判定序与 core-vm 主装载链 `LogicalLineReader.readAllLines` 的同款
 * 先例逐位同源（UTF-32 LE 必须先于 UTF-16 LE 判，前缀 FF FE 与后者重叠；spec:
 * EncodingHandler.cs:20-26 头 3 字节判 UTF-8 BOM + :27-32 StreamReader 的
 * detectEncodingFromByteOrderMarks 判其余 BOM，顺序 FF FE 00 00 → FF FE →
 * FE FF → 00 00 FE FF）。UTF-8 BOM 仍**不加**分支：EF BB BF 是合法 UTF-8 前缀，
 * 严格解出的首字符 U+FEFF 由 [ModImportController.firstFunctionNameOf] 的
 * trimStart 剥掉（主装载链 readAllLines 的 UTF-8 BOM 分支同效），保持既有路径
 * 逐字节不变。
 */
object ModSourceCodec {

    /** 日文回落编码 = CP932（`windows-31j`）；JVM 缺这个字符集时退回 `Shift_JIS` 等价近似。 */
    val CP932: Charset =
        runCatching { Charset.forName("windows-31j") }.getOrElse { Charset.forName("Shift_JIS") }

    /** BOM 字节常量（FF / FE / 00）：字面量只在这一处，[decode] 只看签名表。 */
    private const val BOM_BYTE_FF: Int = 0xFF
    private const val BOM_BYTE_FE: Int = 0xFE
    private const val BOM_BYTE_00: Int = 0x00

    /** BOM 剥离长度：两字节族（UTF-16 LE/BE）与四字节族（UTF-32 LE/BE）。 */
    private const val BOM_LEN_2: Int = 2
    private const val BOM_LEN_4: Int = 4

    /** 四张 BOM 签名，书写顺序即 [decode] 的判定序（UTF-32 LE 必须先于 UTF-16 LE）。 */
    private val BOM_UTF32_LE: IntArray = intArrayOf(BOM_BYTE_FF, BOM_BYTE_FE, BOM_BYTE_00, BOM_BYTE_00)
    private val BOM_UTF16_LE: IntArray = intArrayOf(BOM_BYTE_FF, BOM_BYTE_FE)
    private val BOM_UTF16_BE: IntArray = intArrayOf(BOM_BYTE_FE, BOM_BYTE_FF)
    private val BOM_UTF32_BE: IntArray = intArrayOf(BOM_BYTE_00, BOM_BYTE_00, BOM_BYTE_FE, BOM_BYTE_FF)
    /**
     * BOM 判定序与 core-vm `LogicalLineReader.readAllLines` 逐位同源
     * （spec: EncodingHandler.cs:20-32；UTF-32 LE 先于 UTF-16 LE 判，前缀重叠）。
     * 无 BOM 才走严格 UTF-8 → CP932 回落（[decodeUtf8OrCp932]）。
     */
    fun decode(bytes: ByteArray): String = when {
        bytes.hasBom(BOM_UTF32_LE) ->
            String(bytes, BOM_LEN_4, bytes.size - BOM_LEN_4, Charsets.UTF_32LE)
        bytes.hasBom(BOM_UTF16_LE) ->
            String(bytes, BOM_LEN_2, bytes.size - BOM_LEN_2, Charsets.UTF_16LE)
        bytes.hasBom(BOM_UTF16_BE) ->
            String(bytes, BOM_LEN_2, bytes.size - BOM_LEN_2, Charsets.UTF_16BE)
        bytes.hasBom(BOM_UTF32_BE) ->
            String(bytes, BOM_LEN_4, bytes.size - BOM_LEN_4, Charsets.UTF_32BE)
        else -> decodeUtf8OrCp932(bytes)
    }

    /**
     * 前缀逐字节比对：签名与字节前缀全等才算命中（长度不足一律 false）。
     *
     * 抽成签名表 + 本函数后，分支数从 16 个逐字节比较降到 4 个调用，
     * 判定序仍由 [decode] 的 when 序与签名表书写序共同锁死（UTF-32 LE 先于 UTF-16 LE）。
     */
    private fun ByteArray.hasBom(signature: IntArray): Boolean =
        size >= signature.size &&
            signature.indices.all { this[it] == signature[it].toByte() }

    /**
     * 严格 UTF-8 解不动才回落 CP932。
     *
     * **判定维持（ERA-W4 复核，非收口项）**：回落档是宽松 REPLACE（坏字节 → U+FFFD），
     * 而原版 CP932 解码器是 `DecoderFallback.ExceptionFallback`（EncodingHandler.cs:67-71，
     * 坏字节抛）→ `EraStreamReader.Open` 吞成 false → **整文件跳过**（EraStreamReader.cs:50-59）。
     * 本函数无「读失败」回传通道，改严格须给解码失败补一条明确的导入失败口径，且
     * core-vm 同族 TODO 同样未接（LogicalLineReader.kt TODO(verify)：原版严格解码回退
     * 本波未接）——两边口径必须同步收口（本对象 KDoc 的对账义务），core 车道不归
     * 本路所有 ⇒ 跨车道，需组长接线，不单边硬改。语料侧实测：core 波 3,818 个 .ERB
     * 严格 CP932 失败 0 例（LogicalLineReader.kt TODO 记录），宽解只影响病态字节的
     * 失败形态，不影响真实口上包。
     */
    private fun decodeUtf8OrCp932(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        String(bytes, CP932)
    }
}

/**
 * 口上 zip 整包的解包口（纯 JVM `java.util.zip`，不碰 Android API；zip 字节在堆里，
 * 量级由 `ModStore.MAX_MOD_BYTES` 的读取闸兜住）。
 *
 * ## 条目筛选
 *
 * 解出 `.ERB`/`.ERH` 条目（[ModStore.hasErbExtension] / [ModStore.hasErhExtension]
 * 的大小写不敏感口径）与**角色模板** `Chara*.csv` 条目（[isCharaTemplateCsv] 的
 * fail-closed 名单）；txt/其余 csv/图片等条目跳过**不报错**——口上包夹带 readme 与
 * 素材是常态。目录条目（名字以 `/` 或 `\` 结尾）与空名条目同样跳过。
 *
 * `Chara*.csv` 是 ERA-A2「ERB 数据轨加可攻略新角色」的随包模板通道：这类条目由
 * [ModImportController.import] 在 ⓪ 展开后**分流**到 `mods/rt2/<packageId>.chara/`
 * 落盘，不进编译源面 `flat`（CSV 不是 ERB 语句）。[unpack] 的 keep 谓词把它与
 * ERB/ERH 一起收进来只是为了共用同一趟 [entriesWhere] 闸扫描，调用方必须按
 * [isCharaTemplateCsv] 再分一次流。
 *
 * ## 条目名编码探测
 *
 * 社区口上包主流是 Windows 打包（条目名 CP932），跨平台打包用 UTF-8；`java.util.zip`
 * 不做启发，选错 charset 时日文条目名变乱码（留档名不可读）。整包字节已在堆里，
 * 按两种 charset 各扫一遍条目名（零内容读取），「乱码名」（含 U+FFFD——两种 decoder
 * 对非法序列都 REPLACE 出它）少者胜，平手取 UTF-8。文本**内容**不受此影响：
 * 条目字节统一走 [ModSourceCodec] 的 UTF-8/CP932 解码口。
 *
 * ## 资源上限闸（不可信输入）
 *
 * 条目数 / 单条目体积 / 整包体积 / 压缩比 / 条目重名由 [ModZipGuard] 在**读流时**边读边
 * 计数，越限立刻抛 [ModZipGuard.Rejected] 早退（绝不先把条目读完再检查——检查之前堆
 * 已经爆了）。计数口径是整包所有条目（含被过滤掉的），[entriesWhere] 的单趟扫描同时
 * 承担「读命中条目进堆」与「整包过闸」两件事，资源面二扫读数与 ⓪ 一致。
 *
 * ## 失败面（调用方折成 STORAGE）
 *
 * 闸门拒绝抛 [ModZipGuard.Rejected]（[ModImportController.import] 单独 catch 折成拒因
 * 文案）；加密条目（zip 标准加密位）在内容读取时抛 [ZipException]；坏 zip / 非 zip 字节
 * 在 [nextEntry][ZipInputStream.getNextEntry] 即抛。三者都从 [unpack] 冒泡，由
 * [ModImportController.import] 捕获折成 STORAGE 明确报错，禁静默产出乱字节。
 */
object ModZip {

    /** 解出的一个源条目：[name] 保留 zip 内相对路径（排序、编译 relPath 与报错定位都用它）。 */
    class Entry(val name: String, val bytes: ByteArray)

    /**
     * 一份 zip 的**扫描快照**（D1）：charset 判定 + 条目名 + 已读字节，一条导入链内复用。
     *
     * 为什么需要它：改动前每次 `entriesWhere` / `entryNames` / `fixedEntryBytes` 都各自先跑
     * **两趟 charset 探针**再跑一趟内容扫描；一条导入链有五个调用点（源面 unpack、code.mod 探测、
     * 资源面、媒体面、pack.json），累计 15–21 趟整包解压。charset 与条目名对同一份 zip 恒等，
     * 重复探测纯属浪费。
     *
     * 缓存键是**字节数组对象身份**：调用链里各处拿到的都是同一个 `PickedModFile.bytes` 实例，
     * 命中即证明是同一份字节（不改写 zip 字节是既有纪律）。不按内容哈希命中——那要给每次调用
     * 付一趟 12 MiB 的哈希，正好抵消省下来的收益。
     */
    class Snapshot internal constructor(
        /** 条目名择优结果；本快照内所有扫描都用它。 */
        val charset: Charset,
        /** 非目录条目名（保持 zip 内顺序）。 */
        val names: List<String>,
    ) {
        /** 已读字节的谓词级缓存：同一谓词第二次问不再重扫。 */
        internal val byPredicate = LinkedHashMap<Int, List<Entry>>()

        /** 是否命中过内容扫描（诊断用，测试断言「同一谓词不重扫」）。 */
        internal var contentPasses: Int = 0
            private set

        internal fun remember(predicateKey: Int, entries: List<Entry>): List<Entry> {
            contentPasses++
            byPredicate[predicateKey] = entries
            return entries
        }
    }

    /**
     * 快照缓存：按字节数组**身份**记住最近几份 zip 的快照。
     *
     * 只留 [SNAPSHOT_CACHE_SIZE] 份：导入链按包串行推进，同时活着的一般只有 1–2 份 zip；
     * 留 4 份足够覆盖「外层包 + 内层 code.mod」这种嵌套，又不会把整条批量导入的 zip 全钉在堆里。
     */
    private val snapshotCache = ArrayList<Pair<ByteArray, Snapshot>>(SNAPSHOT_CACHE_SIZE)

    /** 诊断读数：本进程累计的内容扫描趟数（D1 前后对比用，不参与任何业务判定）。 */
    private val passCounter = java.util.concurrent.atomic.AtomicLong()

    /** 本进程累计的内容扫描趟数（测试与性能探针读它做前后对比）。 */
    fun contentPassCount(): Long = passCounter.get()

    /** 清零读数（测试用；生产不调用）。 */
    fun resetContentPassCount() {
        passCounter.set(0L)
    }

    /**
     * 取 [zipBytes] 的快照；同身份已在缓存里就直接复用。
     *
     * 构建成本 = 一趟 charset 判定（UTF-8 干净时**早退**，不跑 CP932 那趟）+ 一趟条目名扫描；
     * 之后所有谓词都从 [Snapshot.names] 过滤，只有真正要字节的谓词才各扫一趟内容。
     */
    internal fun snapshotOf(zipBytes: ByteArray): Snapshot = synchronized(snapshotCache) {
        val hit = snapshotCache.firstOrNull { (key, _) -> key === zipBytes }
        if (hit != null) {
            // 命中即挪到队尾（最近使用）。
            snapshotCache.remove(hit)
            snapshotCache.add(hit)
            return@synchronized hit.second
        }
        val charset = nameCharsetOf(zipBytes)
        val names = scanEntryNames(zipBytes, charset)
        val snapshot = Snapshot(charset, names)
        snapshotCache.add(zipBytes to snapshot)
        while (snapshotCache.size > SNAPSHOT_CACHE_SIZE) snapshotCache.removeAt(0)
        snapshot
    }

    /** displayName 是否为口上 zip 包（`.ZIP` 尾段，大小写不敏感、必须有主名）。 */
    fun isZipName(name: String): Boolean = hasFoldedExtension(name, ".ZIP")

    /** 按条目名编码探测解出全部源条目与随包角色模板；两者皆无时返回空表。 */
    fun unpack(zipBytes: ByteArray): List<Entry> =
        entriesWhere(zipBytes) {
            ModStore.hasErbExtension(it) || ModStore.hasErhExtension(it) || isCharaTemplateCsv(it)
        }

    /**
     * 按 [keep] 筛条目名、**只把命中条目的字节进堆**（未命中的不 copy，资源面里的大图不会
     * 因为「顺便看一眼」进堆两次）。
     *
     * 目录项判定与 [unpack] 同一套（空名 / `'/'` / `'\\'` 收尾一律跳过）；[keep] 收到的是
     * zip 内原始条目名（未归一）。资源面（[ModImportAssets]）用它只捞 `.assets/` 候选。
     *
     * **单趟同时过 [ModZipGuard] 闸**：每个条目的字节都流式读一遍（跳过的条目也读、只是不
     * 进堆），条目数 / 单条目 / 整包 / 压缩比 / 重名任一越限立刻抛 [ModZipGuard.Rejected]。
     * 跳过的条目绝不能靠 [ZipInputStream.getNextEntry] 内部丢弃——那样闸就看不到它们的
     * 解压量，炸弹可以藏在任意非源条目里。
     *
     * **charset 与条目名走 [snapshotOf]**（D1）：同一份 zip 的第二次、第三次调用不再重跑
     * charset 探针；同一谓词的第二次调用直接命中谓词级缓存。
     */
    fun entriesWhere(zipBytes: ByteArray, keep: (String) -> Boolean): List<Entry> {
        val snapshot = snapshotOf(zipBytes)
        val key = predicateKeyOf(snapshot.names.filter(keep))
        snapshot.byPredicate[key]?.let { return it }
        val entries = readEntries(zipBytes, snapshot.charset, keep)
        return snapshot.remember(key, entries)
    }

    /**
     * 只列条目名、**不把任何条目字节进堆**（资源前缀探测用：素材包里可能有几十 MB 图，不能为了
     * 看一眼目录把它们读进堆）。目录项判定同 [entriesWhere]。
     *
     * **走快照**（D1）：条目名与 charset 对同一份 zip 恒等，这里直接返回
     * [snapshotOf] 已算好的名单，**零解压**。原先这条路径要先跑两趟 charset 探针再整包排一遍水，
     * 是导入链里最贵的重复扫描之一。
     *
     * 语义保持：返回的仍是「非目录条目名」，顺序即 zip 内顺序。
     */
    fun entryNames(zipBytes: ByteArray): List<String> = snapshotOf(zipBytes).names

    /**
     * 取**固定名**条目的字节；条目不在、或解压后超过 [maxBytes] ⇒ null（一律按「没有该条目」
     * 处理）。包元数据读取专用：边读边数字节，超限立刻放弃并返回，不把整段内容读进堆
     * （坏档/恶意包不能靠一条元数据条目把导入拖成 OOM）。
     *
     * **单趟同时过 [ModZipGuard] 五道闸**（与 [entriesWhere] / [entryNames] 同款）：非目标条目
     * 显式 [ModZipGuard.readThrough] 丢弃读计数——绝不能靠 [ZipInputStream.getNextEntry] 内部的
     * closeEntry 排水，那样闸看不到目标条目之前任意条目的解压量，压缩炸弹可以藏在它们里面
     * （M1-003 同坑；目标条目超 [maxBytes] 时改由「读尽后按尺寸弃用」处理，剩余数据同样全程
     * 计数）。调用面两类：外层包 zip（⓪ 已整包过闸 ⇒ 五道闸是幂等复核，不误伤）与 `code.mod`
     * 产物的**内层** zip（外层闸只管 `code.mod` 条目解压后的文件字节，内层再压缩是新的压缩域，
     * 没有 ⓪ 可借 ⇒ 这里就是内层的唯一体积闸）；越闸抛 [ModZipGuard.Rejected]，内层调用方
     * （[ModDexCarrierSource.readMeta]）必须就地折叠成单包归因行，不许把装配带崩。
     */
    fun fixedEntryBytes(zipBytes: ByteArray, entryName: String, maxBytes: Int): ByteArray? {
        val progress = ModZipGuard.Progress(zipBytes.size.toLong())
        ZipInputStream(ByteArrayInputStream(zipBytes), snapshotOf(zipBytes).charset).use { zin ->
            var found: ByteArray? = null
            while (found == null) {
                val item = zin.nextEntry ?: break
                progress.beginEntry(item.name)
                val sink = if (item.name == entryName) ByteArrayOutputStream() else null
                ModZipGuard.readThrough(zin, item.name, progress, sink)
                if (sink != null && sink.size() <= maxBytes) {
                    found = sink.toByteArray()
                }
            }
            return found
        }
    }

    /**
     * 条目名 charset 择优：两种候选（[Charsets.UTF_8] / CP932）各扫一遍条目名，
     * 「乱码名」（含 U+FFFD——两种 decoder 对非法序列都 REPLACE 出它）少者胜，平手取 UTF-8。
     *
     * 候选池就是 [NAME_CHARSETS]：**同一对** charset 也供 [looksLikeAssetPack] 双探，
     * 严禁改一处漏一处（改编码口径须两边同步）。
     *
     * **早退（D1）**：UTF-8 探针乱码数为 0 时直接返回 UTF-8，跳过 CP932 那趟。
     * 等价性可证：原判据是 `utf8 <= cp932`，而 cp932 计数恒 >= 0 ⇒ `utf8 == 0` 时该式恒真，
     * 早退与原判据在**每一个**输入上结论相同，不是近似。
     */
    private fun nameCharsetOf(zipBytes: ByteArray): Charset {
        val utf8Bad = mojibakeNameCount(zipBytes, Charsets.UTF_8)
        if (utf8Bad == 0) return Charsets.UTF_8
        val cp932Bad = mojibakeNameCount(zipBytes, ModSourceCodec.CP932)
        return if (utf8Bad <= cp932Bad) Charsets.UTF_8 else ModSourceCodec.CP932
    }

    /**
     * 按已定 charset 扫一遍条目名（不把内容进堆），**五道闸照过**。委托见 [scanZipEntryNames]。
     */
    private fun scanEntryNames(zipBytes: ByteArray, charset: Charset): List<String> =
        scanZipEntryNames(zipBytes, charset)

    /** 内容扫描：按 [keep] 把命中条目的字节进堆，单趟过五道闸。委托见 [readZipEntries]。 */
    private fun readEntries(zipBytes: ByteArray, charset: Charset, keep: (String) -> Boolean): List<Entry> =
        readZipEntries(zipBytes, charset, keep).also { passCounter.incrementAndGet() }
}

/**
 * 尾段扩展名逐字符 ASCII 折叠比较（与 ModStore.hasNamedExtension 的 foldCase 同思路，
 * locale 无关）。**两侧都折**：extension 常量写成大写、实际文件名常是小写，只折一侧
 * 会让判定永不命中（2026-11 实际踩过：`pack.zip` 判不成 zip，整包被当文本源编译）。
 *
 * 放在 [ModZip] 之外：纯字符串工具，不碰对象状态；对象方法数已到 detekt 阈值，
 * 工具函数不占名额。
 */
private fun hasFoldedExtension(name: String, extension: String): Boolean {
    val start = name.length - extension.length
    var matched = start > 0
    var i = 0
    while (matched && i < extension.length) {
        matched = name[start + i].lowercaseChar() == extension[i].lowercaseChar()
        i++
    }
    return matched
}

/**
 * 随包角色模板的 fail-closed 名单判定（ERA-A2 收录面）：只有条目**主名**以 `Chara`
 * 开头（大小写不敏感，与 CharaCsvLoader 的 `CHARA*.csv` 发现口径一致）且以 `.csv`
 * 结尾（大小写不敏感、主名非空）才收；其余 CSV（`data.csv` / `BGI.csv` 等）一律不收。
 *
 * 路径穿越与绝对路径一并拒：条目名以 `/` / `\` 开头、或含 `..` 段时不算模板
 * （[ModZip.entriesWhere] 的 keep 谓词返回 false ⇒ 条目被流式读过后丢弃，绝不进堆；
 * 落盘也只取主名，不按条目名建目录）。纯字符串函数，不碰对象状态。
 */
fun isCharaTemplateCsv(entryName: String): Boolean {
    val normalized = entryName.replace('\\', '/')
    val safePath = entryName.isNotEmpty() && !entryName.startsWith('/') && !entryName.startsWith('\\') &&
        normalized.split('/').none { it == ".." }
    val base = normalized.substringAfterLast('/')
    return safePath && base.length > CHARA_PREFIX.length &&
        base.regionMatches(0, CHARA_PREFIX, 0, CHARA_PREFIX.length, ignoreCase = true) &&
        hasFoldedExtension(base, CHARA_CSV_EXTENSION)
}

/** [isCharaTemplateCsv] 的主名前缀与扩展名（大写常量给 [hasFoldedExtension] 折两侧用）。 */
private const val CHARA_PREFIX = "chara"
private const val CHARA_CSV_EXTENSION = ".CSV"

/**
 * 乱码条目名计数：名字含 U+FFFD 替换符 = 该 charset 解错了条目名。
 *
 * 放在 [ModZip] 之外：只依赖 zip 字节与 charset，不碰任何对象状态；口上包对象的方法数已到
 * detekt 阈值，纯工具函数不占名额。
 *
 * 扫到 [ModZipGuard.MAX_ENTRIES] 条就停：本函数只是「前若干条名字够不够判 charset」的
 * 启发式，不能先被条目洪泛拖成整包扫描（真越限由随后的 [ModZip.entriesWhere] 抛闸）。
 *
 * 条目内容**显式丢弃读、带总预算**（[PROBE_DISCARD_BUDGET]）：本探针是整条导入 / 预览链
 * **第一个触碰条目内容的点**（charset 未定，守卫流建不出来），而
 * [ZipInputStream.getNextEntry] 的 closeEntry 会把当前条目剩余数据完整解压丢弃——不计数
 * 的话，压缩炸弹条目在这里被全量 inflate（64 MiB 压缩可放大到数十 GB）且守卫的早退闸
 * 完全看不见。预算爆掉就停探、**不抛**：charset 只是启发式，这包横竖会被随后的守卫闸以
 * 体积类拒因拒绝（拒因与 charset 无关），探针结果无所谓。刻意不挂
 * [ModZipGuard.Progress]：重名闸按解码后的名字判定，UTF-8 探针把 CP932 合法名解成
 * U+FFFD 塌缩串会误判重名——探针层不许新增任何抛点（否则合法 Shift-JIS 包会被误拒）。
 *
 * **解码异常必须折算成「该 charset 最差」而不是冒泡（D1 修根因）**：`ZipInputStream` 的条目名
 * 解码走 `String(bytes, charset)` 语义，遇到非法序列**直接抛 `IllegalArgumentException`**
 * （实测：CP932 条目名喂给 UTF-8 流，`getNextEntry` 就抛 `malformed input off : 0`），
 * 而不是像 `newDecoder().onMalformedInput(REPLACE)` 那样产出 U+FFFD。原实现没接这个异常，
 * 后果是**任何 CP932 条目名的包在 charset 探针阶段直接炸**，`nameCharsetOf` 根本走不到比较那一步。
 * 这里按「该 charset 一条名都读不出来」处理（计数拉满），判定序自然落到另一个候选上。
 */
private fun mojibakeNameCount(zipBytes: ByteArray, charset: Charset): Int {
    var bad = 0
    var seen = 0
    var budgetLeft = PROBE_DISCARD_BUDGET
    val outcome = runCatching {
        ZipInputStream(ByteArrayInputStream(zipBytes), charset).use { zin ->
            while (seen < ModZipGuard.MAX_ENTRIES && budgetLeft > 0L) {
                val item = zin.nextEntry ?: break
                seen++
                if (item.name.indexOf('\uFFFD') >= 0) bad++
                budgetLeft -= discardWithinBudget(zin, budgetLeft)
            }
        }
    }
    // 读名就炸 ⇒ 这个 charset 一条名都解不出来，按最差计（见 KDoc）。
    return if (outcome.isFailure) Int.MAX_VALUE else bad
}

/**
 * charset 探针丢弃读的总预算（[mojibakeNameCount] 两次探针各自独立计一次）。复用
 * [ModZipGuard.MAX_TOTAL_BYTES]（整包解压上界同口径，不新增阈值）：守卫放行的包总解压量
 * 不会越过它 ⇒ 探针预算对合法包永不触发，charset 判定与无预算时完全一致；只有注定被守卫
 * 拒掉的包才会把预算吃穿，而那种包的 charset 判定结果无关紧要。
 */
private const val PROBE_DISCARD_BUDGET: Long = ModZipGuard.MAX_TOTAL_BYTES

/**
 * 把 [zin] 当前条目剩余数据读到结尾（丢弃，不进堆），最多 [budget] 字节；返回实际读到的
 * 字节数。超预算就停（单块粒度，与 [ModZipGuard.readThrough] 的早退粒度同源）。调用方预算
 * 归零后**不得再推进** [ZipInputStream.getNextEntry]，否则 closeEntry 会把半截条目的剩余
 * 数据无预算地丢完，预算闸就被绕开了。
 */
private fun discardWithinBudget(zin: ZipInputStream, budget: Long): Long {
    val buffer = ByteArray(ModZipGuard.READ_CHUNK_BYTES)
    var total = 0L
    while (total < budget) {
        val read = zin.read(buffer)
        if (read < 0) break
        total += read
    }
    return total
}

/**
 * 快照缓存的容量：按包串行推进时同时活着的 zip 一般 1–2 份（外层包 + 内层 `code.mod`），
 * 留 4 份足够覆盖嵌套，又不会把整条批量导入的 zip 全钉在堆里。
 */
private const val SNAPSHOT_CACHE_SIZE: Int = 4

/**
 * 谓词级缓存键：命中的条目名集合。
 *
 * 用**名字集合**而不是谓词对象身份：调用点每轮都新建 lambda，按身份永远命中不了；
 * 而「同一份 zip + 同一批命中条目」等价于同一个谓词（谓词只按条目名判定，不看内容）。
 * 键取排序后的名字，保证与遍历顺序无关。
 */
private fun predicateKeyOf(matched: List<String>): Int = matched.sorted().hashCode()

/**
 * 按已定 charset 扫一遍条目名（不把内容进堆），**五道闸照过**。
 *
 * `beginEntry` 判条目数 / 重名，`readThrough(out = null)` 判单条目 / 整包 / 压缩比并显式排水
 * （不能靠 `getNextEntry` 的 closeEntry 排水，那样闸看不见炸弹条目的解压量）。
 * 返回**已过滤目录项**的名单，顺序即 zip 内顺序。
 *
 * 放文件级而不是对象成员：理由同 [hasFoldedExtension]（对象函数数已顶 detekt 阈值）。
 */
private fun scanZipEntryNames(zipBytes: ByteArray, charset: Charset): List<String> {
    val names = ArrayList<String>()
    val progress = ModZipGuard.Progress(zipBytes.size.toLong())
    ZipInputStream(ByteArrayInputStream(zipBytes), charset).use { zin ->
        var item = zin.nextEntry
        while (item != null) {
            val name = item.name
            progress.beginEntry(name)
            ModZipGuard.readThrough(zin, name, progress, out = null)
            if (!isZipDirectoryEntry(name)) names += name
            item = zin.nextEntry
        }
    }
    return names
}

/**
 * 内容扫描：按 [keep] 把命中条目的字节进堆，单趟过五道闸。
 *
 * 与 [scanZipEntryNames] 的区别只有两点：命中条目才建 `ByteArrayOutputStream`（未命中的仍读、
 * 只为计数与排水），以及返回带字节的 [ModZip.Entry]。
 */
private fun readZipEntries(
    zipBytes: ByteArray,
    charset: Charset,
    keep: (String) -> Boolean,
): List<ModZip.Entry> {
    val progress = ModZipGuard.Progress(zipBytes.size.toLong())
    val entries = ArrayList<ModZip.Entry>()
    ZipInputStream(ByteArrayInputStream(zipBytes), charset).use { zin ->
        while (true) {
            val item = zin.nextEntry ?: break
            val name = item.name
            progress.beginEntry(name)
            val out = if (isZipDirectoryEntry(name) || !keep(name)) null else ByteArrayOutputStream()
            ModZipGuard.readThrough(zin, name, progress, out)
            if (out != null) entries += ModZip.Entry(name, out.toByteArray())
        }
    }
    return entries
}

/**
 * 目录条目判定：空名 / `'/'` 收尾 / `'\\'` 收尾（个别 Windows 打包器的写法）都算目录。
 *
 * 三处扫描（内容扫描 / 条目名扫描 / charset 探针）的目录口径必须逐字一致，故单点持有。
 * 放文件级：理由同 [hasFoldedExtension]。
 */
private fun isZipDirectoryEntry(name: String): Boolean =
    name.isEmpty() || name.endsWith('/') || name.endsWith('\\')
