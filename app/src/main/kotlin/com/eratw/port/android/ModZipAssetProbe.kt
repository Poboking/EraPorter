package com.eratw.port.android

import com.eratw.port.platform.storage.ResourcePackStore
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

internal object ModZipAssetProbe {
    /**
     * 判定 zip 是否「像素材包」——跨卡指路（2026-11）：素材包被选进补丁（MOD）导入卡时，
     * 报错要指向「素材导入」卡，而不是只说没有 `.ERB`/`.ERH` 条目。
     *
     * [ModImportController.import] 只在 [unpack] 解出 0 条 `.ERB`/`.ERH` 时才问本函数：
     * 判 true 换成素材包指路文案；判 false（真·空口上包）维持既有 zipNoEntriesFormat。
     * 含 `.ERB`/`.ERH` 的口上包根本走不到这里，所以「口上包夹带素材」不会被误判。
     *
     * ## 判据（与 [ResourcePackStore] 的投放合同逐条同源）
     *
     * 1. 任一条目路径含 `resources` 或 `sound` 段（素材卡的两个投放根；段名 ASCII 大小写
     *    不敏感，与 [ResourcePackStore.normalizeEntry] 的段匹配同口径）；
     * 2. 根级（允许外面包一层下载目录——GitHub 的 zip 常带 `<repo>-master/`，素材卡同样
     *    允许一层包裹）出现 `BGI.csv` 文件、`背景图` 段或 `游戏bgm` 段：前者是背景图包
     *    的索引，后两者是「只丢一棵裸目录」的两种常见包形态（与 [ResourcePackStore] 的
     *    [ResourcePackStore.BACKGROUND_DIR] / [ResourcePackStore.BGM_DIR] 同一组常量）。
     *
     * ## charset 双探（与 [unpack] 同源）
     *
     * 素材包条目名常是中文 Windows 的 GBK / 日文 Windows 的 CP932 字节：按 UTF-8 解出的
     * `背景图` 是一串替换符，只探一种编码会漏判。两种候选各扫一遍、任一命中即算——
     * 与 [nameCharsetOf] 是**同一对** charset（那边按乱码计数择优，这边只求命中）。
     *
     * ## 失败面
     *
     * 空字节 / 坏 zip 一律 false：本函数只是「指路」的加分项，任何读不出来的形态都回到
     * 调用方的既有文案，绝不允许把一种失败改写成另一种。只读条目名、不读条目内容。
     */
    fun looksLikeAssetPack(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return NAME_CHARSETS.any { charset -> containsAssetEntryOrFalse(bytes, charset) }
    }

    /**
     * [looksLikeAssetPack] 的单档扫描：坏 zip 在条目名层就抛；一种 charset 抛不排除另一种能读，逐档兜住
     * （「坏 zip 一律 false」的口径见 [looksLikeAssetPack] 失败面）。
     */
    private fun containsAssetEntryOrFalse(zipBytes: ByteArray, charset: Charset): Boolean =
        try {
            containsAssetEntry(zipBytes, charset)
        } catch (expected: Exception) {
            // 预期内：任何读不出来的形态都回到调用方的既有文案，绝不把一种失败改写成另一种。
            false
        }

    /**
     * [looksLikeAssetPack] 的单档扫描：整包条目名扫完，任一命中 [isAssetEntryPath] 即真。
     *
     * 命中不提前返回：中途抛错（半截坏 zip）由调用方整档判 false——「坏 zip 一律 false」
     * 的口径要的是**整包可读**才敢指路，扫一半就下结论会把损坏包误报成素材包。
     */
    private fun containsAssetEntry(zipBytes: ByteArray, charset: Charset): Boolean {
        var hit = false
        ZipInputStream(ByteArrayInputStream(zipBytes), charset).use { zin ->
            while (true) {
                val item = zin.nextEntry ?: break
                if (isAssetEntryPath(item.name)) hit = true
            }
        }
        return hit
    }

    /**
     * 单个条目名（zip 内相对路径）是否落在素材卡的投放合同里，判据见 [looksLikeAssetPack]。
     * 反斜杠当分隔符（个别 Windows 打包器这么写条目名）；`.` 与空段丢掉后再判。
     */
    private fun isAssetEntryPath(rawName: String): Boolean {
        val segments = rawName.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        // 任一结果段落在素材卡的投放根下（路径中间的 resources / sound 同样算）。
        val inAssetRoot = segments.any {
            it.equals(ResourcePackStore.RESOURCES_DIR, ignoreCase = true) ||
                it.equals(ResourcePackStore.SOUND_DIR, ignoreCase = true)
        }
        // 根级：原样一条，或剥掉一层外层包裹（下载 zip 常见 `<repo>-master/`）。
        val inRoot = listOf(segments, segments.drop(1)).any { root ->
            root.isNotEmpty() && (
                root[0].equals(BGI_CSV, ignoreCase = true) ||
                    root[0].equals(ResourcePackStore.BACKGROUND_DIR, ignoreCase = true) ||
                    root[0].equals(ResourcePackStore.BGM_DIR, ignoreCase = true)
                )
        }
        return inAssetRoot || inRoot
    }

    /** 条目名双探的 charset 候选：与 [nameCharsetOf] 的择优池是**同一对**（禁两边各写一套）。 */
    private val NAME_CHARSETS: List<Charset> = listOf(Charsets.UTF_8, ModSourceCodec.CP932)

    /**
     * 背景图包根级的索引文件名（[looksLikeAssetPack] 判据 2）：`resources/背景图` 的图片靠
     * 这份 CSV 注册进资源表，孤零零一张它也是背景图包；[ResourcePackStore] 里同名逻辑
     * 走「目录里的 csv」聚合判定，无同名常量，故在此点名。
     */
    private const val BGI_CSV = "BGI.csv"

}
