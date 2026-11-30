package com.eratw.port.android

import com.eratw.port.platform.storage.ModStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 包身份解析（C1）：把**作者自述包名**（`eratw-pack.json` 的 `packageId`）纳入磁盘身份。
 *
 * ## 为什么需要这一层
 *
 * 源包的磁盘身份是 `kojo-` + sha256(排序后的源文件名集合) 前 8 位（
 * [ModImportController.packageIdFor]）—— 它保证「同集合重导 = 同一身份」，但对作者面有两个
 * 结构性副作用（任务书 B-1 取证）：
 * - **改名即成新包**：作者加一个 `.ERB`、或改一个源文件名，源清单变了 ⇒ 派生出第二个身份，
 *   同一份口上包在盘上变成两个包（两份产物、两段 storage、注册表两份短 id），旧的那份残留；
 * - **跨包同名源互覆**：两个不同作者包提供同名源文件时，`mods/` 是扁平目录，后导的会覆盖
 *   先前留档的源，先前那个包的重编会拿别人的源编译出产物。
 *
 * 本对象只做**身份去重**（组长裁定：不做「保留上一版」，回滚 = 作者重发旧版）：
 * 盘上落一小份台账侧车 `<磁盘身份>.packid`（内容 = 作者自述包名），重导时按自述包名找回
 * **原盘上身份**，从而复用同一份四件套与同一段 storage；自述包名与盘上任何包都不冲突时
 * 身份仍走内容哈希（既有行为逐字不变）。
 *
 * ## 判据边界（为什么侧车坏了不回退到「猜」）
 *
 * - 侧车缺失 / 坏档 ⇒ 该包**没有可用的作者身份映射**，解析退回内容哈希身份（= C1 之前的
 *   行为）。这里不存在「按坏侧车装载」：台账只回答「该落回哪个身份」，读不出就不猜，
 *   代价只是这一次可能派生新身份，不会把两个包的文件混到一起（跨包同名在
 *   [resolve] 的冲突判据里是硬拒）。
 * - 命中映射后**必须**再过一次同名源冲突判据：作者 A 的包改名后落回原身份，但新源清单
 *   若与**别的**已装包同名，仍然整包拒导——身份复用不能变成跨包覆盖的旁路。
 */
internal object ModPackageIdentity {

    /** 侧车首行（版本闸；改格式必须换这一行，老读端据此判坏档而不是误读）。 */
    internal const val HEADER_LINE: String = "RT2PACKID/1"

    /** 侧车字节上限：两行 ASCII 包名远小于它；超限直接判坏档（不读进堆）。 */
    internal const val MAX_SIDECAR_BYTES: Long = 256L

    /** 原子写临时文件名前缀（与 `.codeid` 同形状：点前缀 + `.tmp` 结尾）。 */
    private const val TEMP_PREFIX: String = ".packid-"

    /** 原子写临时文件名后缀。 */
    private const val TEMP_SUFFIX: String = ".tmp"

    /** 行数 = 头 + 包名 + 空尾行（末尾换行切出来是三个元素）。 */
    private const val LINE_COUNT: Int = 3

    /** 侧车文件名（唯一拼装出口；包成员面引用这里，不再另写字面量）。 */
    fun fileName(diskPackageId: String): String = diskPackageId + ModPackageInventory.PACK_ID_EXTENSION

    /** 一次解析的结论：要么落定盘上身份，要么被跨包同名源挡住（整包拒导）。 */
    internal sealed interface Resolution {
        /**
         * 落定身份。[reused] = true 表示命中作者身份台账、复用盘上既有身份（改名重导）；
         * false = 按内容哈希身份落盘（新包，或身份与内容一致的老路径）。
         */
        data class Resolved(val diskId: String, val reused: Boolean) : Resolution

        /** 同名源已被 [ownerDeclaredId]（缺省时用 [ownerDiskId]）的包留档 ⇒ 本次不得覆盖。 */
        data class Conflict(val sourceName: String, val ownerDiskId: String, val ownerDeclaredId: String?) : Resolution
    }

    /** 盘上一个已装包的只读快照（身份解析与冲突判据的输入）。 */
    private class Installed(
        val diskId: String,
        val declaredId: String?,
        val sourceNames: Set<String>,
    )

    /**
     * 解析本次导入该落哪个盘上身份。
     *
     * 判据顺序（每一步都只看盘上已装包与本次源清单，不猜）：
     * 1. 作者自述包名非空且盘上有包映射到它 ⇒ **复用该包的磁盘身份**（改名重导不再派新生份）；
     * 2. 否则身份 = [contentId]（内容哈希，C1 之前的唯一判据；新包走这条）；
     * 3. 无论走 1 还是 2，只要本次源清单与**另一个**已装包留档的源同名 ⇒ [Resolution.Conflict]
     *    （整包拒导：`mods/` 是扁平目录，同名必互相覆盖，先前那个包的重编会拿错源）。
     *
     * @param rt2Dir `mods/rt2/`（只读扫描；不存在 = 空盘，走内容身份）
     * @param contentId 内容哈希身份（[ModImportController.packageIdFor] 的产物）
     * @param declaredId 作者自述包名（已过 `PACK_ID_RE` 形态闸；null = 没声明/没采信）
     * @param sourceNames 本次去重后的留档名（已排序或未排序都可，本函数只用集合语义）
     */
    fun resolve(
        rt2Dir: File,
        contentId: String,
        declaredId: String?,
        sourceNames: List<String>,
        /**
         * 同名源的**真覆盖**判定：`true` = 本次要写的字节与盘上留档不同（真会改掉别人的源）。
         *
         * 为什么要内容级而不是只看名字：两条既有内部路径会「用同一批留档源原地重写」——
         * 存量 `.patch` 迁移器把 `mods/` 里全部留档源原样重编成一个包、A1 负控在同一源清单上
         * 换声明包名重导。它们读的就是文件本身、写回同样字节，不存在「覆盖别人」的问题；
         * 只看名字会把这两条路径一并判死。缺省 `true` = 无字节面的调用方（预览）按最保守判。
         */
        overwritesArchived: (String) -> Boolean = { true },
    ): Resolution {
        val installed = scanInstalled(rt2Dir)
        // 1) 作者身份台账命中 ⇒ 复用那个盘上身份（改名重导 / 换源清单重导）。
        val mapped = declaredId?.let { declared -> installed.firstOrNull { it.declaredId == declared } }
        val target = mapped?.diskId ?: contentId
        // 2) 目标身份上已装的那个包，是不是**同一个包**（可原地替换）？
        //    - 命中台账 ⇒ 是（上面已判）；
        //    - 盘上还没有这个身份 ⇒ 是（新装）；
        //    - 老包没有自述包名（C1 之前装的声明包，身份仍是内容哈希）⇒ 是（本次按自述包名接手）；
        //    - 其余（自述包名不同 / 一方没声明另一方声明了）⇒ **不是同一个包**：
        //      它也在同名冲突的判据里，否则「同名跨包」就会以「目标身份相同」的名义互相覆盖。
        val targetPack = mapped ?: installed.firstOrNull { it.diskId == target }
        val samePack = targetPack == null ||
            targetPack.declaredId == declaredId ||
            (declaredId != null && targetPack.declaredId == null)
        val wanted = sourceNames.toHashSet()
        val owner = installed
            .asSequence()
            .filter { pack -> !samePack || pack.diskId != targetPack?.diskId }
            .mapNotNull { pack ->
                conflictingNameOf(pack, wanted)
                    ?.takeIf { name -> overwritesArchived(name) }
                    ?.let { name -> pack to name }
            }
            .minByOrNull { (pack, name) -> pack.diskId + "\n" + name }
        return if (owner == null) {
            Resolution.Resolved(target, reused = target != contentId)
        } else {
            Resolution.Conflict(owner.second, owner.first.diskId, owner.first.declaredId)
        }
    }

    /**
     * 写 / 清身份台账侧车（导入链在四件套提交**之前**调用，fail-closed：写失败即整包拒导）。
     *
     * [declaredId] 非空 ⇒ 原子写 `<diskId>.packid`；为空 ⇒ 删掉旧侧车（重导去掉了
     * `eratw-pack.json` 时不留陈旧映射，与 `.codeid` 的「无代码产物反向清理」同口径）。
     *
     * @throws IOException 目录不可建 / 写失败 / 改名失败（调用方按整包拒导处理）
     */
    fun record(rt2Dir: File, diskPackageId: String, declaredId: String?) {
        if (declaredId == null) {
            clearOrThrow(rt2Dir, diskPackageId)
        } else {
            writeDeclaredId(rt2Dir, diskPackageId, declaredId)
        }
    }

    /** 无声明面的反向清理：删不掉即抛（调用方按整包拒导处理）。 */
    private fun clearOrThrow(rt2Dir: File, diskPackageId: String) {
        if (!clear(rt2Dir, diskPackageId)) {
            throw IOException("身份台账侧车删除失败：${File(rt2Dir, fileName(diskPackageId)).absolutePath}")
        }
    }
    /** 原子写侧车：[HEADER_LINE] + 自述包名（tmp + fsync + 换名；失败清 tmp 并抛）。 */
    private fun writeDeclaredId(rt2Dir: File, diskPackageId: String, declaredId: String) {
        require(ModEnablement.isValidPackageId(diskPackageId)) { "非法磁盘包名：$diskPackageId" }
        require(ModEnablement.isValidPackageId(declaredId)) { "非法自述包名：$declaredId" }
        if (!rt2Dir.isDirectory && !rt2Dir.mkdirs() && !rt2Dir.isDirectory) {
            throw IOException("无法创建 rt2 目录：${rt2Dir.absolutePath}")
        }
        val target = File(rt2Dir, fileName(diskPackageId))
        val tmp = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, rt2Dir)
        val outcome = runCatching {
            FileOutputStream(tmp).use { out ->
                out.write((HEADER_LINE + "\n" + declaredId + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            moveReplacing(tmp, target)
        }
        if (outcome.isFailure) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw IOException("身份台账侧车写入失败：${target.absolutePath}", outcome.exceptionOrNull())
        }
    }

    /** 读侧车（不抛、不修；缺失 / 坏档一律 null = 无映射，退回内容身份）。 */
    fun readDeclaredId(rt2Dir: File, diskPackageId: String): String? {
        val file = File(rt2Dir, fileName(diskPackageId))
        val text = if (file.isFile && file.length() <= MAX_SIDECAR_BYTES) {
            runCatching { String(file.readBytes(), Charsets.UTF_8) }.getOrNull()
        } else {
            null
        }
        return parseDeclaredId(text)
    }

    /** 线格式判据（单点）：3 行 + 头行准确 + 第二行过包名形态闸，否则 null。 */
    private fun parseDeclaredId(text: String?): String? {
        val lines = text?.split('\n')
        val wellFormed = lines != null && lines.size == LINE_COUNT && lines[LINE_COUNT - 1].isEmpty() &&
            lines[0] == HEADER_LINE && ModEnablement.isValidPackageId(lines[1])
        return lines?.takeIf { wellFormed }?.get(1)
    }

    /** 删侧车（幂等；返回 true = 文件已不在）。 */
    fun clear(rt2Dir: File, diskPackageId: String): Boolean {
        val file = File(rt2Dir, fileName(diskPackageId))
        if (!file.exists()) return true
        return file.delete() || !file.exists()
    }

    /** 名字是否已被 [pack] 留档（[wanted] 里的第一个命中；确定性：按名字序最小的一件）。 */
    private fun conflictingNameOf(pack: Installed, wanted: Set<String>): String? =
        pack.sourceNames.filter { it in wanted }.minWithOrNull { a, b -> ModStore.compareNames(a, b) }

    /**
     * 扫盘上已装包：磁盘身份 → (自述包名, 留档源名单)。
     *
     * 只读、全程 runCatching（目录不可读 = 空表）。身份来源 = `<id>.packid`；留档源名单来源 =
     * `<id>.sources`（[ModPackageInventory.storedSourceNames] 的同一口径，读不出 = 空表 ⇒
     * 不参与同名冲突判据，保守放行——它本来就没有可覆盖的留档）。
     */
    private fun scanInstalled(rt2Dir: File): List<Installed> {
        val entries = rt2Dir.listFiles() ?: return emptyList()
        val declared = HashMap<String, String>(entries.size)
        val sources = HashMap<String, Set<String>>(entries.size)
        for (entry in entries) {
            if (!entry.isFile) continue
            val name = entry.name
            when {
                name.endsWith(ModPackageInventory.PACK_ID_EXTENSION) -> {
                    val diskId = name.removeSuffix(ModPackageInventory.PACK_ID_EXTENSION)
                    readDeclaredId(rt2Dir, diskId)?.let { declared[diskId] = it }
                }
                name.endsWith(ModPackageInventory.SOURCES_EXTENSION) -> {
                    val diskId = name.removeSuffix(ModPackageInventory.SOURCES_EXTENSION)
                    sources[diskId] = runCatching { ModPackageInventory.storedSourceNames(rt2Dir, diskId) }
                        .getOrNull().orEmpty().toHashSet()
                }
            }
        }
        return (declared.keys + sources.keys).map { diskId ->
            Installed(diskId = diskId, declaredId = declared[diskId], sourceNames = sources[diskId].orEmpty())
        }
    }

}

/**
 * 侧车换名（放在对象外只为对象的方法数闸：`ModPackageIdentity` 已顶 detekt 档）。
 *
 * 语义与原子性照旧：先试 `ATOMIC_MOVE`，平台不支持再「删目标 → 改名」。
 */
private fun moveReplacing(tmp: File, target: File) {
    val atomic = runCatching {
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }
    if (atomic.isSuccess) return
    if (target.exists() && !target.delete()) throw IOException("无法替换身份台账侧车：${target.name}")
    if (!tmp.renameTo(target)) throw IOException("无法落盘身份台账侧车：${target.name}")
}

/** [ModImportController.resolveImportIdentity] 的结论：要么落定盘上身份，要么已折成失败面。 */
internal sealed interface ImportIdentityResolution {
    /** 通过：本次导入落到 [diskId]（产物名 / 留档 / storage 段都按它走）。 */
    data class Allowed(val diskId: String) : ImportIdentityResolution

    /** 拒导：跨包同名源已被别人的包占着，盘上零改动。 */
    data class Denied(val failure: ModImportOutcome.Failed) : ImportIdentityResolution
}

/**
 * 导入链 ②′ 身份段（E3-2 **纯搬移**，2026-11-29：原 `ModImportController.import` 里
 * `// ---- ②′ C1：包身份解析 ----` 起的那一段，逐字搬到这里，只把「返回失败面」改成
 * 折进 [ImportIdentityResolution.Denied] 让调用方 return）。
 *
 * 为什么归 `ModPackageIdentity.kt`：这一段的每个判据都只问身份层的问题——本次该落哪个盘上
 * 身份、同名源是否已属别人的包、内容相同的重写算不算互覆；写盘 / 编译 / 事务一概不碰。
 * 留在 `import()` 里会让「身份」这件事横跨两个文件（E3-2 第一刀，改完 `import()` 从 35 行
 * 注释+分支降到 4 行调用）。
 *
 * **行为零变化**的判据：`ModImportControllerSplitTest` 钉接线形状（resolve 只在身份文件、
 * `import()` 只调用一次）；行为面由全量 app 套件前后对照 + C1 的 `ModPackageIdentityTest` 覆盖。
 *
 * @param modsDir `mods/` 根（`.packid` 台账与留档源都在它下面，`rt2` 子目录由这里拼）。
 */
internal fun ModImportController.resolveImportIdentity(
    modsDir: File,
    packMeta: PackMeta,
    deduped: List<PickedModFile>,
    copy: ModImportCopy,
): ImportIdentityResolution {
    // 身份不再是「源文件名集合哈希」的一言堂：作者自述包名（`eratw-pack.json` 的
    // `packageId`）一旦与盘上某个包的台账命中，本次就**落回那个身份**（原地替换），
    // 于是「作者改一个源文件名 = 派生第二个包、旧包残留」不再发生（任务书 B-1）。
    // 反过来，两个不同包提供同名源时 `mods/` 扁平目录必互相覆盖（先前那个包的重编会
    // 拿别人的源编译），这条在门口整包拒导，盘上零改动。
    // 读点在编译前、留档前：身份要喂给编译（产物名 = 身份）与依赖体检（selfPackageId）。
    val selfPackageId = packageIdFor(deduped.map { it.diskName })
    val incomingSourceBytes = deduped.associateBy { it.diskName }
    val identity = ModPackageIdentity.resolve(
        rt2Dir = File(modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME),
        contentId = selfPackageId,
        declaredId = packMeta.packageId,
        sourceNames = deduped.map { it.diskName },
        // 同名源只有在**字节不同**时才算真覆盖：内容相同的原地重写（存量 .patch 迁移、
        // 同源清单重导）不构成「互覆源」，不该被判死。
        overwritesArchived = { name ->
            val incoming = incomingSourceBytes[name]?.bytes
            val archived = File(modsDir, name)
            if (incoming == null || !archived.isFile) {
                true
            } else {
                !runCatching { archived.readBytes() }.getOrDefault(ByteArray(0)).contentEquals(incoming)
            }
        },
    )
    if (identity is ModPackageIdentity.Resolution.Conflict) {
        val owner = identity.ownerDeclaredId ?: identity.ownerDiskId
        return ImportIdentityResolution.Denied(
            failed(
                ModImportFailureKind.IDENTITY,
                copy.fill(copy.sourceNameConflictFormat, identity.sourceName, owner),
                IllegalStateException("源文件名跨包冲突：${identity.sourceName} 已属 $owner"),
            ),
        )
    }
    return ImportIdentityResolution.Allowed((identity as ModPackageIdentity.Resolution.Resolved).diskId)
}
