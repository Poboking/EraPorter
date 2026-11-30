package com.eratw.port.android

import com.eratw.port.core.config.EffectiveConfig
import com.eratw.port.core.frontend.RenameDictionary
import java.io.File

/**
 * 批导入的**共享编译上下文**（D2，任务书 Wave D）：一批 N 个包共用同一份 base 上下文 +
 * 符号表 + 换名字典，而不是每包各算一遍（原读数 N×6s，`buildPatchSymbolTable` 里
 * `GameDataLoader.load` 灌 CSV + `UserKeywordTables.foldSnapshot` 走 ERB 树那两段是主项）。
 *
 * ## 为什么可以共享（语义等价的依据）
 *
 * 每包编译吃的东西里，**只有包自己的源在变**：base 侧车（`program.meta`）、CSV 数据面、
 * `emuera.config` 三档配置、`ERB` 下的 `.ERD` 表 折叠表在同一批里逐字相同。所以「读一次、N 项复用」
 * 与「每项各读一次」产出**逐字节相同的产物**——判据不是「跑得快」，是 `ModImportBatchD2Test`
 * 的逐字节相等用例（批内 3 包 vs 逐个单包，产物 SHA-256 全部相等）。
 *
 * ## 失效判据（沿用产物戳，并补数据面）
 *
 * 命中条件 = [stampOf] 与上次相同。戳的组成：
 * - **产物戳**：`erbc.v1/program.erbc` 与 `program.meta` 的（大小 + mtime）——与
 *   [BaseArtifactCache] 同一口径，玩家换包 / 覆盖安装即失配；
 * - **数据面戳**：`CSV/` 与 `ERB/` 两目录的直接子项清单（名 + 大小 + mtime）、游戏根下
 *   `*.config`——符号表与换名字典吃这些文件（`GameDataLoader` 读 CSV、`foldSnapshot` 走 ERB、
 *   `loadChainFromDisk` 读三档配置），只钉产物戳会让「批内有人改了 CSV / 配置」吃到旧表。
 *
 * 已知边界（照实写，不假装全覆盖）：ERB 树里**子目录内文件的内容**变化不会进戳（见
 * `ERB/` 只取一层 + 空目录），因为穷举整棵 ERB 树做戳等于把 `foldSnapshot` 的遍历成本原样
 * 付一遍，D2 的收益就没了。现实中 ERD/ERB 变更必然伴随基座重编译（产物戳同时变），
 * TODO(verify)：若将来出现「批导入进行中 ERB 子树被独立改写」的用例，这条判据要跟着加。
 *
 * ## 生命周期
 *
 * 一个批次一个实例（[ModImportController.importBatch] 现建现用，随批结束被 GC 回收）：
 * 不做进程级缓存——批与批之间可能隔很久（玩家换包、重启游戏），跨批复用只会把「过期读数的
 * 窗口」从秒级放大到会话级，而单包导入路径本来就该现读（`shared` 为 null 时行为零变化）。
 */
class ModBatchCompileCache {

    /**
     * 一次派生出来的编译输入：生效配置 + 符号表 + 换名字典（+ 换名缺失告警）。
     *
     * 四者同源同生同灭（都从 [gameRoot] 的现盘数据面派生），所以收成一个读数一起缓存——
     * 只缓存符号表而每包重读配置/字典，剩下那两段仍然 N 次。
     */
    internal class Derived(
        val effective: EffectiveConfig,
        val symbol: SymbolTableBuild,
        val rename: Map<String, String>?,
        val renameWarning: String?,
    )

    private var stamp: String? = null
    private var base: BaseCompileContext? = null
    private var derived: Derived? = null

    /** 真实读 base 的次数（单测判据：一批 3 项必须 = 1，不是 3）。 */
    var baseReads: Int = 0
        private set

    /** 真实派生符号表 / 配置 / 字典的次数（单测判据：一批 3 项必须 = 1，不是 3）。 */
    var derives: Int = 0
        private set

    /**
     * 取本批的 base 上下文：戳相同就复用，否则现读（[read] 只在未命中时调用）。
     *
     * 戳变了会连派生读数一起作废（[derived]）：base 的侧车与 CSV 是派生的输入，两者必须
     * 出自同一份戳，否则会出现「新 base + 旧符号表」这种最难查的错配。
     */
    fun baseOf(gameRoot: File, read: () -> BaseCompileContext): BaseCompileContext {
        val now = stampOf(gameRoot)
        val cached = base
        if (now == stamp && cached != null) return cached
        val fresh = read()
        stamp = now
        base = fresh
        derived = null
        baseReads++
        return fresh
    }

    /**
     * 取本批的派生编译输入（配置 + 符号表 + 换名字典）：戳相同就复用，否则用 [make] 现派生。
     *
     * [make] 的入参由调用方在闭包里捕好（它要用的 base 由 [baseOf] 先取——调用顺序是
     * base → 派生，见 [ModImportController.compileToModule]）。
     */
    internal fun derivedOf(gameRoot: File, make: () -> Derived): Derived {
        val now = stampOf(gameRoot)
        val cached = derived
        if (now == stamp && cached != null) return cached
        if (now != stamp) {
            // 戳在 base 读完之后又变了（理论上只有并发改写游戏文件才可能）：作废 base，
            // 让下一项的 [baseOf] 重新读一遍——宁可多读一次，也不要「新派生 + 旧 base」。
            stamp = now
            base = null
        }
        val fresh = make()
        derived = fresh
        derives++
        return fresh
    }

    companion object {

        /** 产物目录 / 文件名（[LoadPipeline] 的口径；这里只用来拼戳，不参与装载判定）。 */
        private const val ARTIFACT_SUBDIR = "erbc.v1"
        private const val PROGRAM_FILE = "program.erbc"
        private const val META_FILE = "program.meta"
        private const val CSV_SUBDIR = "CSV"
        private const val ERB_SUBDIR = "ERB"
        private const val CONFIG_SUFFIX = ".config"

        /**
         * 现盘数据面的戳（见类头的组成说明）。纯读、不抛：读不到的文件 / 不存在目录退化成
         * 固定标记（`-`），两侧读数一致就不会误命中。
         */
        fun stampOf(gameRoot: File): String {
            val sb = StringBuilder(STAMP_INITIAL_CAPACITY)
            val artifactDir = File(gameRoot, ARTIFACT_SUBDIR)
            appendFileStamp(sb, File(artifactDir, PROGRAM_FILE))
            appendFileStamp(sb, File(artifactDir, META_FILE))
            appendDirStamp(sb, File(gameRoot, CSV_SUBDIR))
            appendDirStamp(sb, File(gameRoot, ERB_SUBDIR))
            // 三档配置的候选位置：游戏根与 CSV 目录下的 *.config（不写死具体档名——
            // 档名清单是 core 的私有常量，这里只按后缀取，避免第二份清单）。
            appendConfigStamps(sb, gameRoot)
            appendConfigStamps(sb, File(gameRoot, CSV_SUBDIR))
            return sb.toString()
        }

        private fun appendConfigStamps(sb: StringBuilder, dir: File) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(CONFIG_SUFFIX) }
                ?.sortedBy { it.name }
                ?: return
            for (file in files) appendFileStamp(sb, file)
        }

        private fun appendFileStamp(sb: StringBuilder, file: File) {
            if (file.isFile) {
                sb.append(file.name).append('|').append(file.length()).append('|')
                    .append(file.lastModified()).append(';')
            } else {
                sb.append(file.name).append('|').append(MISSING_MARK).append(';')
            }
        }

        /** 目录戳 = 直接子项清单（名 + 大小 + mtime + 是否目录），按名排序保证稳定。 */
        private fun appendDirStamp(sb: StringBuilder, dir: File) {
            val entries = dir.listFiles()?.sortedBy { it.name } ?: return
            for (entry in entries) {
                sb.append(entry.name).append('|')
                    .append(if (entry.isDirectory) DIR_MARK else entry.length().toString()).append('|')
                    .append(entry.lastModified()).append(';')
            }
        }

        private const val MISSING_MARK = "-"
        private const val DIR_MARK = "d"
        private const val STAMP_INITIAL_CAPACITY = 512
    }
}
