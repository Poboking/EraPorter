package com.eratw.port.android

import com.eratw.port.platform.storage.ModStore
import java.util.Locale

/**
 * 导入链**全部体积上限的唯一真相**（D4）。
 *
 * ## 治的是什么
 *
 * 改动前同一个「一个包能有多大」在三处各写一个数，且互相矛盾：
 *
 * | 落点 | 旧值 | 语义 |
 * |---|---|---|
 * | `ModZipGuard.MAX_TOTAL_BYTES` | 32 MiB | 整包解压总闸（防 zip bomb 与堆爆） |
 * | `ModStore.MAX_MOD_BYTES` | 64 MiB | 单文件 / 整包 zip 的**压缩后**字节（读取口） |
 * | `ModImportMediaAssets.MAX_MEDIA_TOTAL_BYTES` | 48 MiB | 媒体面两树合计（= 资源 16 + 音频 32） |
 *
 * 矛盾在于：解压总闸 32 MiB **先于**媒体 48 MiB 命中 ⇒ 媒体那 48 MiB 的上限永远不可达，
 * 它后面还挂着 16 MiB 资源与 32 MiB 音频两个分项，同样不可达。玩家看到的「媒体超限」文案
 * 实际上永远不会出现，真正拦他的是「整包体积超过上限」——两个读数各说各话。
 *
 * ## 现在的关系（一条等式 + 一条不等式）
 *
 * ```
 * 归档解压总闸 ARCHIVE_TOTAL_BYTES = 源预算 SOURCE_TOTAL_BYTES + 媒体预算 MEDIA_TOTAL_BYTES
 * 媒体预算     MEDIA_TOTAL_BYTES    = 资源 RESOURCE_TOTAL_BYTES + 音频 SOUND_TOTAL_BYTES
 * 读取口       ModStore.MAX_MOD_BYTES >= ARCHIVE_TOTAL_BYTES
 * ```
 *
 * 前两条是**派生**（代码里就是加法，不是三个手写的数），第三条是**关系**：压缩后字节不可能
 * 大于解压后字节，所以读取口只要不小于总闸就一定不抢在解压闸前面拦人。这一条由
 * [ModImportLimitsTest] 钉住——将来有人调大总闸而忘了看读取口，测试会红。
 *
 * ## 为什么总闸取「分项之和」而不是把分项压进旧总闸
 *
 * 两个分项都有实测依据：资源 16 MiB 与音频 32 MiB 来自 ADR-014 D5（第三方口上包的真实素材
 * 量级），源 16 MiB 对现网口上包（实测纯 ERB 约 12 MB）留约 1.3 倍余量。旧总闸 32 MiB 是
 * 估值，没有实测支撑；**用有依据的分项去定没依据的总闸**，方向才对。反过来把分项压到 32 MiB
 * 以内，等于凭一个估值去收紧有实测依据的上限，会拒掉现网能导的包。
 *
 * ## 已知代价（不隐藏）
 *
 * 总闸从 32 抬到 64 MiB 意味着最坏情况下 `entriesWhere` 一次把 64 MiB 命中字节读进堆
 * （媒体面：zip 压缩字节 + 该次命中字节）。堆安全的前提是「一次只捞一类条目」——源面 / 资源面 /
 * 媒体面各自调用一次 `entriesWhere`，不会同时持有全部。真机 512 MiB 挡位下的峰值**未实测**，
 * 记 `TODO(verify)`：需真机导入一个接近 64 MiB 解压量的包并读堆账面。
 */
object ModImportLimits {

    /** 1 MiB 的字节数（所有上限按它换算，避免散落魔法数）。 */
    const val BYTES_PER_MIB: Long = 1024L * 1024L

    /**
     * 源面累计预算：一次导入的 `.ERB`/`.ERH` 条目解压后字节之和。
     *
     * 现网口上包实测纯 ERB 约 12 MB（蕾米莉亚色情特化 v1.3，54 个 .ERB），16 MiB 留约 1.3 倍
     * 余量。单条目另有 [ModZipGuard.MAX_ENTRY_BYTES] 8 MiB 的闸，两者不重复。
     */
    const val SOURCE_TOTAL_BYTES: Long = 16L * BYTES_PER_MIB

    /** 资源面（图/文）累计预算：与 [ModImportAssets.MAX_RESOURCE_TOTAL_BYTES] 同源。 */
    const val RESOURCE_TOTAL_BYTES: Long = 16L * BYTES_PER_MIB

    /** 音频面累计预算：与 ADR-014 D5 的实测口径同源。 */
    const val SOUND_TOTAL_BYTES: Long = 32L * BYTES_PER_MIB

    /** 媒体面两树合计预算：**派生**，不手写数字（改分项自动跟上）。 */
    const val MEDIA_TOTAL_BYTES: Long = RESOURCE_TOTAL_BYTES + SOUND_TOTAL_BYTES

    /**
     * 整包解压总闸：**派生** = 源预算 + 媒体预算。
     *
     * 这条等式就是「总闸与分项有明确关系」的落地：任一改分项，总闸自动跟上，不会再出现
     * 「分项上限高于总闸 ⇒ 永远不可达」。
     */
    const val ARCHIVE_TOTAL_BYTES: Long = SOURCE_TOTAL_BYTES + MEDIA_TOTAL_BYTES

    /**
     * 读取口与总闸的关系自检：压缩后字节不可能大于解压后字节 ⇒ 读取口必须 >= 总闸。
     *
     * 生产不调用它（编译期常量，`const` 之间无法在编译期断言）；[ModImportLimitsTest] 拿它当
     * 判据，将来调大总闸而忘了看读取口时测试红。写成函数而不是 `require`，是为了不在对象
     * 初始化期抛（那会把整个导入链带崩，而这是个构建期就该发现的问题）。
     */
    fun readPortCoversArchive(): Boolean = ModStore.MAX_MOD_BYTES >= ARCHIVE_TOTAL_BYTES

    /** MiB 读数：文案与闸共用同一换算（不许两处各写一个 `/ 1024 / 1024`）。 */
    fun toMib(bytes: Long): Long = bytes / BYTES_PER_MIB

    /**
     * 一位小数的 MiB 读数（玩家面文案用）：与 [toMib] 同一换算，精度不同只为读数感。
     *
     * 预览预警与重编拒绝都用它——两个入口报「超了多少」必须同一种写法，否则玩家会看到
     * 同一个包在两处显示不同的数。
     */
    fun mibText(bytes: Long): String =
        String.format(Locale.ROOT, "%.1f", bytes.toDouble() / BYTES_PER_MIB)

    /**
     * 源面预算拒绝原因（供 `ModImportCopy.saveSourceFailedFormat` 的 `{0}` 槽）。
     *
     * 为什么复用既有文案键而不是新开一条：`saveSourceFailedFormat` 的语义就是「这份源没能
     * 通过存储闸」，超预算正是其中一种；原因里已点名实测读数与上限，玩家能看懂「太大了」。
     * 新开键要同步三语文案表与形状闸计数（那条纪律在 [ModImportCopyShapeTest]），本 lane
     * 不该为此扩面。
     *
     * 措辞刻意点明「源文件合计」而不是「整包」：这是源面预算（[SOURCE_TOTAL_BYTES]），与
     * 解包总闸（[ARCHIVE_TOTAL_BYTES]）是两道不同的闸，玩家/取证都不该混淆。
     */
    fun sourceBudgetReason(totalBytes: Long): String =
        "源文件合计 $totalBytes 字节，超过源面上限 ${toMib(SOURCE_TOTAL_BYTES)} MiB（${SOURCE_TOTAL_BYTES} 字节）"

    /**
     * 源面预算闸：返回超限原因，未超返回 null。
     *
     * **执行点**在 `ModImportController.import` 的 ⓪′ 去重之后、编译之前（那里才是源面最终
     * 名单）：早于编译 = 不白编译一遍，晚于去重 = 不会把被丢弃的重复条目算进预算。
     *
     * 为什么必须有这道闸：解包总闸 [ARCHIVE_TOTAL_BYTES] 是「整个 zip 解压量」的闸，单条目
     * [ModZipGuard.MAX_ENTRY_BYTES] 只限单文件；一个 60 MiB 的纯源包能同时满足这两条，却会
     * 一次性把 60 MiB 源文本全拉进堆 —— 那正是 512 MiB 挡位 OOM 的路径。源面预算把这条
     * 路径按住，且它是**总闸的组成部分**（总闸 = 源 + 媒体），不是另立一道更严的闸。
     */
    fun sourceBudgetViolation(totalBytes: Long): String? =
        if (totalBytes > SOURCE_TOTAL_BYTES) sourceBudgetReason(totalBytes) else null

    /** 一组源文件的字节合计（Long 累加，防 Int 溢出）。 */
    fun totalBytesOf(byteSizes: Iterable<Int>): Long = byteSizes.fold(0L) { sum, size -> sum + size }
}
