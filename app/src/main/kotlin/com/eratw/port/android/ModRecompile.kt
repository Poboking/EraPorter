package com.eratw.port.android

import com.eratw.port.core.mod.ErbModuleContainer
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.platform.storage.ModStore
import java.io.File

/**
 * 一个已导入 ERB 数据包（`mods/rt2/<packageId>.sources` 有档）的重编快照。
 *
 * [upToDate] 是 make 式判据（本文件 [ModRecompiler.isUpToDate]）：源文件名以 `.sources`
 * 为准，内容判据以 `<packageId>.sources.sha256`（[ModSourceFingerprint]）的摘要集合为准
 * —— 侧车在场时「逐条内容摘要相等 + 两件产物在场非空」才算 upToDate；侧车缺失/坏格式
 * （老包迁移期）退回「产物 mtime 不早于每一份源」的旧判据。`.sources` 线格式仍是仅文件名
 * 一行一条（不塞哈希），内容指纹走独立侧车，因此「内容变了但 mtime 没变」不再漏判。
 */
data class RecompileTarget(
    /** 包标识（`kojo-` 前缀，导入时按源文件名集合算定，重编不许变）。 */
    val packageId: String,
    /** `.sources` 名单里的源文件数。 */
    val sourceCount: Int,
    /** 现役产物字节数（`.erbm` + `.manifest`；缺一件按 0 计）。 */
    val artifactBytes: Long,
    /** 源与产物一致、无需重编。 */
    val upToDate: Boolean,
)

/**
 * 重编结果三态（设置页一按钮三提示的唯一来源；失败路径一律「旧件原样保留」）。
 *
 * [Skipped.reason] 是取证面文案（非 UI 文案表条目）：只有
 * [ModRecompiler.SKIP_REASON_UP_TO_DATE] 是「源没变」的语义常量，其余是诊断串。
 */
sealed interface RecompileResult {
    /** 重编并原子替换成功；[packageId] 与重编前一致。 */
    data class Updated(
        val packageId: String,
        val sourceCount: Int,
        val artifactBytes: Long,
    ) : RecompileResult

    /** 没动手：源没变，或 `.sources` 名单不可解析（半成品包）。 */
    data class Skipped(val packageId: String, val reason: String) : RecompileResult

    /** 动手了但失败；磁盘上的 `.erbm` / `.manifest` 保持重编前状态。 */
    data class Failed(val packageId: String, val message: String) : RecompileResult
}

/**
 * 已导入 ERB 数据包的「重新编译」链（设置页 Mod 管理 → 详情 → 重新编译）。
 *
 * 复用导入链同一条编译/转码/编码实现（[ModImportController.compileToModule]），不另写
 * 编译器调用：重编与导入产出的模块、manifest 由同一套零基线编译器 + RT2 转码器产生，
 * 差别只在落盘口径 —— 导入是整包新装（走 `ModImportController.import` 的 `.sources` →
 * `.sources.sha256` → `.manifest` → `.erbm` 写序），重编是**原位替换既有四件套中的三件**
 * 且 packageId 不变：`.sources` 名单是重编的输入，不改；`.erbm` / `.manifest` /
 * `.sources.sha256` 由 [ModArtifactTransaction] 一次提交（同目录 tmp + fsync → 切换前在
 * staged 文件上解码自检 → 旧件搬备份 → 逐件换名 → 全成才删备份），三件都换成功才返回
 * [RecompileResult.Updated]；任何一步失败由事务把已换掉的件回滚成旧备份（原本不存在则删净），
 * 所以失败时旧件仍在、也不会留「新 `.erbm` + 旧 `.manifest`」撕裂态。指纹侧车与产物同一批换：
 * 只换产物不换指纹会让下一次判据看到「旧内容指纹 + 新产物」，方向刚好是「多一次重编」，
 * 不会误判 upToDate。
 *
 * 进程在提交中途（尤其备份阶段之后、换名之前）被杀仍可能留下「新 `.erbm` + 旧 `.manifest`」：
 * 事务保证的是「失败即回滚」，不是崩溃原子性（跨文件无日志）。此时 `.manifest` 早于新 `.erbm`，
 * upToDate 判据仍为真 —— 记 TODO(verify)，彻底解需线格式升级（版本代数）或启动期一致性校验，
 * 由组长接线。
 */
object ModRecompiler {
    /** [RecompileResult.Skipped.reason] 中「源未变更」的语义常量（UI 据此选提示文案）。 */
    const val SKIP_REASON_UP_TO_DATE: String = "up-to-date"

    /**
     * [RecompileResult.Skipped.reason] 中「`mods/rt2` 写闸被另一条入口占着」的语义常量：
     * 重编是第三个写 `mods/rt2` 的入口（A-4 裁定补登），没抢到闸就一个字节都不许动。
     */
    const val SKIP_REASON_RT2_BUSY: String = "另一次导入正在写 mods/rt2，本次没有开始"

    /** `.sources` 缺失/空名单时的诊断串（半成品包；不参与 UI 文案判定）。 */
    private const val SKIP_REASON_MISSING_SOURCES: String = "缺少可解析的 .sources 源名单"

    /** 扫 [gameRoot]/mods/rt2 下所有 `kojo-*` 数据包的重编快照（坏 `.sources` 不进列表）。 */
    fun targets(gameRoot: File): List<RecompileTarget> = targetsOf(ModStore.modsDirFor(gameRoot))

    /**
     * 对 [packageId] 重编一次：生产路径入口（设置页用；base 上下文 = 设备上已装载的
     * 零基线程序，见 [ProductionBaseCompileContextSource]）。[copy] 只影响编译失败
     * 证据串的语言，与导入链同一套 [ModImportCopy]。
     *
     * 写闸（A-4）：重编是第三个写 `mods/rt2` 的入口，整段重编+替换包在
     * [ModRt2WriteGate.withWriter] 里；闸被别的入口占着 ⇒ 立刻返回
     * [SKIP_REASON_RT2_BUSY] 的 Skipped，一个字节都不动（旧产物原样）。
     */
    fun recompile(
        gameRoot: File,
        packageId: String,
        copy: ModImportCopy = ModImportCopy.ZH,
    ): RecompileResult = RT2_WRITE_GATE.withWriter(
        ModRt2WriteGate.Writer.RECOMPILE,
        onBusy = { RecompileResult.Skipped(packageId, SKIP_REASON_RT2_BUSY) },
    ) {
        val modsDir = ModStore.modsDirFor(gameRoot)
        val controller = ModImportController(
            modStore = ModStore(modsDir),
            baseSource = ProductionBaseCompileContextSource,
            gameRoot = gameRoot,
        )
        recompileWith(controller, modsDir, packageId, copy)
    }

    /** [targets] 的测试缝：mods 根可注入（生产恒 `gameRoot/mods`）。 */
    internal fun targetsOf(modsDir: File): List<RecompileTarget> {
        val rt2Dir = File(modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        val entries = if (rt2Dir.isDirectory) rt2Dir.listFiles().orEmpty() else emptyArray()
        return entries
            .asSequence()
            .filter { it.isFile && it.name.endsWith(ModPackageInventory.SOURCES_EXTENSION) }
            .map { it.name.removeSuffix(ModPackageInventory.SOURCES_EXTENSION) }
            .filter { it.startsWith(ModPackageInventory.PACKAGE_ID_PREFIX) }
            .sorted()
            .mapNotNull { packageId -> targetOf(modsDir, rt2Dir, packageId) }
            .toList()
    }

    /** [recompile] 的测试缝：编译上下文与 mods 根都可注入（分级用例不碰设备产物）。 */
    internal fun recompileWith(
        controller: ModImportController,
        modsDir: File,
        packageId: String,
        copy: ModImportCopy = ModImportCopy.ZH,
    ): RecompileResult {
        val rt2Dir = File(modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        val sourceNames = readSourceNames(rt2Dir, packageId).orEmpty()
        return when {
            sourceNames.isEmpty() ->
                RecompileResult.Skipped(packageId, SKIP_REASON_MISSING_SOURCES)
            isUpToDate(modsDir, rt2Dir, packageId, sourceNames) ->
                RecompileResult.Skipped(packageId, SKIP_REASON_UP_TO_DATE)
            else -> rebuild(controller, modsDir, packageId, sourceNames, copy)
        }
    }

    /**
     * make 式「源没变」判据。两段口径，按指纹侧车是否存在分流：
     *
     * - **有指纹**（本波之后导入/重编/迁移过的包）：`.erbm` 与 `.manifest` 都在场非空，
     *   且 `<packageId>.sources.sha256` 的摘要集合与盘上现源**逐条相等**
     *   （[ModSourceFingerprint]）。这是内容判据：源内容变了哪怕 mtime 更旧也判「要重编」；
     * - **无指纹**（老包迁移期回退）：`.erbm` 与 `.manifest` 都在场非空，且两件产物的
     *   mtime 都不早于任何一份源文件；源文件逐个在场且非空。侧车缺失/坏格式一律走这条，
     *   老包不因新增侧车被判坏。
     *
     * 产物缺一件 = 半成品包（导入中断/GC 前状态），一律判「需要重编」，让重编能把它
     * 补全，而不是当 upToDate 跳过。
     */
    internal fun isUpToDate(
        modsDir: File,
        rt2Dir: File,
        packageId: String,
        sourceNames: List<String>,
    ): Boolean {
        val erbm = File(rt2Dir, packageId + ModPackageInventory.MODULE_EXTENSION)
        val manifest = File(rt2Dir, packageId + ModPackageInventory.MANIFEST_EXTENSION)
        val artifactsReady = erbm.isFile && erbm.length() > 0L &&
            manifest.isFile && manifest.length() > 0L
        val stored = ModSourceFingerprint.readSidecar(rt2Dir, packageId)
        return artifactsReady && if (stored == null) {
            // 老包 mtime 回退判据：每份源都在场非空、且不晚于产物。
            val artifactTime = minOf(erbm.lastModified(), manifest.lastModified())
            sourceNames.all { name ->
                val source = File(modsDir, name)
                source.isFile && source.length() > 0L && source.lastModified() <= artifactTime
            }
        } else {
            ModSourceFingerprint.currentIn(modsDir, sourceNames) == stored
        }
    }
}

/** 源文件读取结果：缺哪一件要能点名上屏（失败提示里带文件名）；超预算在读字节之前就判。 */
private sealed interface SourceRead {
    class Ok(val files: List<PickedModFile>) : SourceRead
    class Missing(val name: String) : SourceRead

    /** D4：源合计超过 [ModImportLimits.SOURCE_TOTAL_BYTES]，在**读字节之前**拒绝。 */
    class OverBudget(val totalBytes: Long) : SourceRead
}

/** 编译结果：只分「产出成功」与「可上屏的失败消息」，调用方不必知道异常种类。 */
private sealed interface BuildOutcome {
    class Built(val artifacts: CompiledModuleArtifacts) : BuildOutcome
    class Failed(val message: String) : BuildOutcome
}

/** 重编主体：读源 → 编译 → 校验包标识 → 原子替换（全部失败路径都不碰正式名）。 */
private fun rebuild(
    controller: ModImportController,
    modsDir: File,
    packageId: String,
    sourceNames: List<String>,
    copy: ModImportCopy,
): RecompileResult {
    val rt2Dir = File(modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
    return when (val read = readSources(modsDir, sourceNames)) {
        is SourceRead.Missing -> RecompileResult.Failed(packageId, "源文件缺失或为空：${read.name}")
        is SourceRead.OverBudget -> RecompileResult.Failed(
            packageId,
            copy.fill(
                copy.recompileSourceBudgetOverFormat,
                ModImportLimits.mibText(read.totalBytes),
                ModImportLimits.mibText(ModImportLimits.SOURCE_TOTAL_BYTES),
            ),
        )
        is SourceRead.Ok -> when (val built = compileModule(controller, read.files, copy, packageId)) {
            is BuildOutcome.Failed -> RecompileResult.Failed(packageId, built.message)
            is BuildOutcome.Built -> finishReplace(rt2Dir, packageId, built.artifacts, read.files)
        }
    }
}

private fun readSources(modsDir: File, sourceNames: List<String>): SourceRead {
    // ---- D4 源面预算：先只看元数据（存在性 + length），在**把任何字节读进堆之前**判 ----
    // 重编是「老包」入口：这些源在 D4 之前导入、可能超过现在的源预算（16 MiB）。直接全量
    // 读进堆正是 512 MiB 挡位 OOM 的路径，所以超预算必须在这里就停，连一个源字节都不读。
    // 缺失/空文件仍优先报更具体的原因（点名字），与既有失败面顺序一致。
    val onDisk = ArrayList<File>(sourceNames.size)
    for (name in sourceNames) {
        val source = File(modsDir, name)
        if (!source.isFile || source.length() <= 0L) return SourceRead.Missing(name)
        onDisk += source
    }
    val totalBytes = onDisk.fold(0L) { sum, source -> sum + source.length() }
    if (ModImportLimits.sourceBudgetViolation(totalBytes) != null) return SourceRead.OverBudget(totalBytes)

    val picked = ArrayList<PickedModFile>(sourceNames.size)
    for (name in sourceNames) {
        val source = File(modsDir, name)
        val bytes = runCatching { source.readBytes() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return SourceRead.Missing(name)
        picked += PickedModFile(name, bytes)
    }
    return SourceRead.Ok(picked)
}

/**
 * 重编的编译相位：**身份按盘上包名传下去**（C1）。重编的语义是「原位替换同一个包」，
 * 身份不该再由 `.sources` 名单二次推算——C1 之后身份可以来自作者身份台账（源文件名改过
 * 但仍是同一个作者包），按名单重算会算出另一个 id 并触发下方「源集合与包标识不符」。
 */
private fun compileModule(
    controller: ModImportController,
    files: List<PickedModFile>,
    copy: ModImportCopy,
    packageId: String,
): BuildOutcome = try {
    BuildOutcome.Built(controller.compileToModule(files, copy, identity = packageId))
} catch (e: ModCompileException) {
    BuildOutcome.Failed(e.message)
}

private fun finishReplace(
    rt2Dir: File,
    packageId: String,
    built: CompiledModuleArtifacts,
    files: List<PickedModFile>,
): RecompileResult {
    if (built.packageId != packageId) {
        return RecompileResult.Failed(
            packageId,
            "源集合与包标识不符（重编产物是 ${built.packageId}），已保留旧件；请重新导入",
        )
    }
    // 指纹按「本次实际参与编译的源字节」算（[PickedModFile.bytes]），不重读盘上文件：
    // 重编与判据之间源文件再被动过也不影响「这批产物对应该批源」这条配对关系。
    val fingerprintBytes = ModSourceFingerprint.bytesFor(files)
    val failure = runCatching { replaceArtifacts(rt2Dir, packageId, built, fingerprintBytes) }.exceptionOrNull()
    return if (failure == null) {
        RecompileResult.Updated(packageId, files.size, artifactBytes(rt2Dir, packageId))
    } else {
        RecompileResult.Failed(packageId, "产物替换失败：${failure.message ?: failure::class.simpleName ?: "null"}")
    }
}

private fun targetOf(modsDir: File, rt2Dir: File, packageId: String): RecompileTarget? {
    val sourceNames = readSourceNames(rt2Dir, packageId).orEmpty()
    if (sourceNames.isEmpty()) return null
    return RecompileTarget(
        packageId = packageId,
        sourceCount = sourceNames.size,
        artifactBytes = artifactBytes(rt2Dir, packageId),
        upToDate = ModRecompiler.isUpToDate(modsDir, rt2Dir, packageId, sourceNames),
    )
}

private fun readSourceNames(rt2Dir: File, packageId: String): List<String>? =
    runCatching { ModPackageInventory.storedSourceNames(rt2Dir, packageId) }.getOrNull()

private fun artifactBytes(rt2Dir: File, packageId: String): Long {
    val erbm = File(rt2Dir, packageId + ModPackageInventory.MODULE_EXTENSION)
    val manifest = File(rt2Dir, packageId + ModPackageInventory.MANIFEST_EXTENSION)
    return (if (erbm.isFile) erbm.length() else 0L) + (if (manifest.isFile) manifest.length() else 0L)
}

/**
 * 三件产物原位原子替换（容器、manifest、内容指纹侧车）——统一走 [ModArtifactTransaction]：
 * 同目录 tmp + fsync → 切换前在 staged 文件上解码自检 → 旧件搬备份 → 逐件换名 → 全成才删备份。
 * 任一环节失败都由事务回滚到旧字节（新包则删净不留半成品），「失败保留旧件」这条对外承诺
 * 由单一实现兜住，本文件不再自备 tmp / 换名 / 回滚三份重复代码。指纹侧车与产物同批换：只换
 * 产物不换指纹会让下次判据看到「旧指纹 + 新产物」，方向是多余的再重编一次，不会误判 upToDate。
 */
private fun replaceArtifacts(
    rt2Dir: File,
    packageId: String,
    built: CompiledModuleArtifacts,
    fingerprintBytes: ByteArray,
) {
    val moduleName = packageId + ModPackageInventory.MODULE_EXTENSION
    val manifestName = packageId + ModPackageInventory.MANIFEST_EXTENSION
    val fingerprintName = packageId + ModPackageInventory.FINGERPRINT_EXTENSION
    ModArtifactTransaction.commit(
        rt2Dir,
        listOf(
            ArtifactPiece(moduleName, built.erbmBytes),
            ArtifactPiece(manifestName, built.manifestBytes),
            ArtifactPiece(fingerprintName, fingerprintBytes),
        ),
        validate = { staged ->
            // 在 staged 临时文件上验真（比「落盘后读回」早一档）：编码器真出了坏字节也不许进正式名。
            val byName = staged.associateBy { it.name }
            ErbModuleContainer.decode(byName.getValue(moduleName).bytes)
            ManifestCodec.decode(byName.getValue(manifestName).bytes)
        },
    )
}
