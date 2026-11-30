package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.loader.ProgramLoader
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/**
 * base 产物的编译上下文（[PatchCompiler] 的全部输入，R7-C1 定义的符号面）。
 *
 * 字段与 [PatchCompiler] 的构造参数一一对应：侧车 [metadata] + base 基线计数
 * [baseCounts] + base `program.erbc` 的 SHA-256（[baseSha256]，补丁头 `base-sha256`
 * 字段与 I3 身份校验同源）+ CSV 根（[csvDir]，灌解析期符号表；null = 没有 CSV 可灌，
 * 解析期只吃侧车与内建符号）+ base 函数签名指纹查询口（[baseSignatures]，R7-① 覆盖声明
 * 的签名来源；缺省恒空串 = 本上下文声明不了覆盖，撞名仍走 I6-② 硬拒）。
 */
class BaseCompileContext(
    val metadata: BootMetadata,
    val baseCounts: PatchCompiler.BaseCounts,
    /**
     * base `program.erbc` 的 SHA-256 提供口（**按需计算**）。
     *
     * 2026-11-27 导入性能波：该摘要唯一消费者是 `.patch` 补丁头的 `base-sha256` 字段，
     * 而 RT2 导入链（`.erbm` + `.manifest`）从不写补丁头、也从不读这个字段 —— 生产面
     * 一次都没有读过它。旧实现却在**每次导入**开头对 364 MiB 产物做一遍流式 SHA-256
     * （真机实测 1.4 s 量级，占整链 11%）。改成惰性后：没人读 = 一次都不算。
     *
     * 保留字段与语义（谁要写 `.patch` 头就现取现算），只是不再替所有人预付这笔钱。
     */
    private val baseSha256Provider: () -> String,
    val csvDir: File?,
    /**
     * base 侧车签名段查询口（大写归一函数键 → 规范指纹串；无该键或无签名段 ⇒ 空串）。
     *
     * 生产实现 = [ModChainAssembly.signatureDirectoryOfFile]（有界尾读 `program.meta`）。
     * 覆盖声明必须有非空指纹：MODERN 档空指纹的覆盖在装配期被签名闸整链拒绝
     * （spec: SymbolCatalog.kt:213-237），届时的报错是启动砖化而不是导入页文案。
     */
    val baseSignatures: (String) -> String = { "" },
) {
    /** 惰性摘要（导入链单线程使用，不需要同步开销）。 */
    val baseSha256: String by lazy(LazyThreadSafetyMode.NONE) { baseSha256Provider() }

    /** 既有调用形态（直接给摘要串）：单测与合成上下文走这条，行为逐字不变。 */
    constructor(
        metadata: BootMetadata,
        baseCounts: PatchCompiler.BaseCounts,
        baseSha256: String,
        csvDir: File?,
        baseSignatures: (String) -> String = { "" },
    ) : this(metadata, baseCounts, { baseSha256 }, csvDir, baseSignatures)
}

/**
 * base 编译上下文的读取口。抽象成接口只为单测：端到端单测注入手工构造的
 * [BaseCompileContext]（mini 侧车 + 合成计数），不需要真的准备 328 MB 的产物。
 *
 * **ADR-011 边界**：本接口的生产实现 [ProductionBaseCompileContextSource] 只被
 * [ModImportController.import]（用户导入动作的响应链）调用；启动路径
 * （[com.eratw.port.android.MainActivity] 的 onCreate / startGameOrDemo）与
 * 游戏循环不得触碰——那条纪律见 `docs/eratw-架构决策记录.md` 的 ADR-011。
 * R7-D1 任务①起导入动作的宿主是 [SettingsActivity]（设置页入口卡）。
 */
fun interface BaseCompileContextSource {
    /** 从游戏根读出 base 编译上下文。任何失败都由调用方折成导入失败上屏。 */
    fun read(gameRoot: File): BaseCompileContext
}

/**
 * 生产实现：`erbc.v1` 的 `program.erbc`（mmap 装载取六个基线计数）+ `program.meta`
 * （侧车符号上下文）+ 流式 SHA-256。
 *
 * mmap 装载出的 [com.eratw.port.core.code.Program] 是方法局部量：六个计数读完即弃，
 * 映射与惰性语句池的文件句柄交给 GC 回收（真机 POSIX 无碍；Windows 单测里临时目录
 * 随测试结束删除，句柄在 GC 前挂着不影响断言）。
 *
 * 侧车与产物**配对性**由调用方约束：导入链读的是游戏根里的现成产物，若玩家中途换包，
 * 侧车与产物错位会在编译期以明确的错误暴露（补丁引用的函数名/常量对不上号），
 * 不做静默补偿。
 */
object ProductionBaseCompileContextSource : BaseCompileContextSource {

    override fun read(gameRoot: File): BaseCompileContext {
        val dir = File(gameRoot, LoadPipeline.ARTIFACT_DIR)
        val programFile = File(dir, LoadPipeline.PROGRAM_FILE)
        val metaFile = File(dir, LoadPipeline.META_FILE)
        if (!programFile.isFile) {
            throw IOException("游戏产物缺失：${programFile.absolutePath}（先完成随包解包才能导入补丁）")
        }
        if (!metaFile.isFile) {
            throw IOException("侧车缺失：${metaFile.absolutePath}（program.meta 必须与 program.erbc 配对存在）")
        }
        // 产物 364 MiB：只做 mmap 取六计数，摘要改成惰性（见下方构造点的注释）。
        // 会话已装载过同一份产物时直接借用（BaseArtifactCache）：导入链不再重付
        // 「mmap 解包 1.6s + 侧车解析 2.9s」，文件戳不符则照旧现读。
        val borrowed = BaseArtifactCache.borrow(programFile, metaFile)
        val program = borrowed?.first ?: ProgramLoader.loadMapped(programFile.toPath())
        val counts = PatchCompiler.BaseCounts(
            instructionCount = program.instructionCount,
            functionCount = program.functions.size,
            statementCount = program.statementCount,
            stringCount = program.stringCount,
            longCount = program.constantCount,
            exprCount = program.exprCount,
        )
        val metadata = borrowed?.second ?: BootMetadata.read(metaFile.toPath())
        return BaseCompileContext(
            metadata,
            counts,
            // 惰性摘要：导入链一次都不读它（见 BaseCompileContext.baseSha256Provider），
            // 这里只把「怎么算」交进去，不再替所有人先算 364 MiB。
            { fileSha256Hex(programFile) },
            File(gameRoot, "CSV"),
            // 覆盖声明的签名来源：侧车尾段的大写归一指纹查询口（读不到 ⇒ 恒空串 ⇒
            // 撞名维持 I6-② 硬拒，绝不产出装配期必被签名闸炸掉的半成品覆盖）。
            ModChainAssembly.signatureDirectoryOfFile(metaFile),
        )
    }

    /**
     * 文件 SHA-256（64 位小写十六进制，[com.eratw.port.core.patch.PatchArtifacts.sha256Hex] 的流式变体）：
     * 1 MiB 缓冲逐块喂，328 MB 的产物不整份进堆。
     */
    fun fileSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath()).use { input ->
            val buffer = ByteArray(SHA256_IO_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sb = StringBuilder(SHA256_HEX_CHARS)
        for (b in digest.digest()) {
            val v = b.toInt() and SHA_HEX_BYTE_MASK
            sb.append(HEX_DIGITS[v ushr SHA_HEX_NIBBLE_BITS]).append(HEX_DIGITS[v and SHA_HEX_NIBBLE_MASK])
        }
        return sb.toString()
    }

    private const val HEX_DIGITS = "0123456789abcdef"

    /** 流式算 SHA-256 的读块大小（1 MiB）：328 MB 的产物不整份进堆。 */
    private const val SHA256_IO_BUFFER_BYTES = 1 shl 20

    /** SHA-256 的十六进制小写摘要长度（32 字节 × 2）。 */
    private const val SHA256_HEX_CHARS = 64

    private const val SHA_HEX_BYTE_MASK = 0xFF
    private const val SHA_HEX_NIBBLE_MASK = 0x0F
    private const val SHA_HEX_NIBBLE_BITS = 4
}
