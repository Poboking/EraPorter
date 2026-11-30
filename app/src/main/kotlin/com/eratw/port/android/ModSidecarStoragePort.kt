package com.eratw.port.android

import com.eratw.port.core.mod.DecisionStateCodec
import com.eratw.port.core.mod.JobSchedulerStateCodec
import com.eratw.port.core.mod.MOD_STORAGE_RESERVED_KEY_PREFIX
import com.eratw.port.core.mod.ModContextImpl
import com.eratw.port.core.mod.ModRuntimeHost
import com.eratw.port.core.mod.ModStorageStore
import com.eratw.port.core.mod.globalSectionsSnapshot
import com.eratw.port.core.mod.loadGlobal
import com.eratw.port.core.mod.remapDurableContexts
import com.eratw.port.core.save.CrossDeviceSidecarStoragePort
import com.eratw.port.core.save.GlobalSidecarStoragePort
import com.eratw.port.core.save.ModCsvValueCodec
import com.eratw.port.core.save.PackageChunk
import com.eratw.port.core.save.SaveService
import com.eratw.port.core.save.SidecarBinding
import com.eratw.port.core.save.SidecarChunkGroups
import com.eratw.port.core.save.SidecarRestoreResult
import com.eratw.port.core.save.SidecarStateSegments
import com.eratw.port.core.save.SidecarSaveBundle
import com.eratw.port.core.save.SidecarStoragePort
import com.eratw.port.core.vars.ModCsvValueBag
import com.eratw.port.core.vars.ModCsvValueRestorer

/**
 * [SidecarStoragePort]（槽档）与 [GlobalSidecarStoragePort]（global.rt2，RT2 C-RES1）的
 * 生产实现：SaveService 抓取/恢复与 [ModStorageStore] 分段之间的桥。
 *
 * ## 分片映射（容器层不解释内容，映射只在本类与本文件内自洽）
 *
 * mod 存储的每包一段（`ModStorageSection`）= .rt2 容器的每包一片（`PackageChunk`）：
 * 片载荷 = 该段的 MST1 编码（`ModStorageSectionCodec.encode(listOf(section))`），
 * 激活/孤儿按快照的 orphan 位分组 —— 同包不可能同时出现在两组（快照本身按包唯一）。
 * 恢复方向：解码各片 → 合并重编 → `ModStorageStore.load(bytes, 已知包集)` 重建容器
 * （已知包 = 本会话激活集，孤儿段原样保留为非激活，口径同容器的「禁用不等于删除」）。
 *
 * 槽档与 global 两个面共用同一份分片源（会话 ModStorageStore）与同一份 SaveService：
 * GLOBAL 域的 Mod 载体（PersistenceDomains.routeOf：Mod + GLOBAL → GLOBAL_RT2）今天
 * 物理上就是会话级 ModStorageStore 本身，SAVEGLOBAL 与 SAVEGAME 都从它取段；但 durable
 * 剧情 checkpoint 只属槽档，global 抓取排除它、恢复保留当前槽值，不被旧 global 覆盖。
 * 容器与恢复语义仍分别走 [SaveService.captureGlobalBundle] / [SaveService.restoreGlobalBundle]
 * （global 实体载荷恒空、不灌内核）与槽档 captureBundle + restoreBundle。
 *
 * 绑定失配 / 容器损坏都只上日志面 + 返回 false（fail-closed 不静默），不外抛打中断读档。
 */
internal class ModSidecarStoragePort(
    private val saveService: SaveService,
    /** 现读会话存储容器（读档 adoptStorage 之后 captures 落在新容器上）。 */
    private val storageProvider: () -> ModStorageStore,
    /** 把重建的容器交还宿主（`ModRuntimeSession.adoptStorage`）。 */
    private val adoptStorage: (ModStorageStore) -> Unit,
    /** 本会话激活的 packageId 集（恢复时判「已知包」）。 */
    private val activePackages: () -> Set<String>,
    /** 决策/任务态缝（W1-DSTATE 判据 1/3；抓取与回灌都经它，null = 未装配 = 无状态段）。 */
    private val decisionStateProvider: () -> ModDecisionJobState?,
    private val logSink: (String) -> Unit,
) : SidecarStoragePort, CrossDeviceSidecarStoragePort, GlobalSidecarStoragePort {

    /**
     * 抓取时的**跳过集**（task-134 ②）：显式卸载过的包，其分段不再随新存档写出
     * ⇒ 段与字节**减在下次存档**（既有存档文件本笔不改写，不重写历史档）。
     *
     * 后期装配而不加构造参数：本类构造签名被 detekt 默认 LongParameterList 阈值盯着
     * （第 7 个参数会新增无 baseline 覆盖的结构性 ID）。attach 里接
     * `ModStorageReclaim.reclaimedPackageIds(rt2Dir)`；缺省空集 = 全表透传的旧行为，
     * 只读快照不受影响。
     */
    internal var reclaimedPackages: () -> Set<String> = { emptySet() }

    /** 当前 freeze 的激活包声明；空外层 = 旧装配/纯测试的 v2 零变化路径。 */
    internal var entityRefDeclarations: () -> Map<String, Map<String, com.eratw.port.core.patch.EntityRefScope>> =
        { emptyMap() }

    /** CSV 写回与侧车其余状态同一提交序列；null = 保持 FileSystemOps 的旧回落路径。 */
    internal var csvRestore: ((
        ModCsvValueBag,
        Map<String, Map<String, com.eratw.port.core.patch.EntityRefScope>>,
        com.eratw.port.core.entity.EntityIdRemapTable,
    ) -> ModCsvValueRestorer.Prepared)? = null

    override fun captureChunks(csv: ModCsvValueBag): SidecarChunkGroups =
        captureChunks(storageProvider().sectionsSnapshot(), csv)

    private fun captureChunks(
        sections: List<com.eratw.port.core.mod.ModStorageSection>,
        csv: ModCsvValueBag = ModCsvValueBag.EMPTY,
    ): SidecarChunkGroups {
        val byPackage = csv.byPackage()
        val active = ArrayList<PackageChunk>()
        val orphan = ArrayList<PackageChunk>()
        val reclaimed = reclaimedPackages()
        var skipped = 0
        for (section in sections) {
            // 显式卸载回收（task-134）：已释放包的段整段不写。孤儿段与激活段同口径——
            // 卸载后重启读档会把这个段读回容器（读侧不舍弃历史档），靠这里让它减在下次存档。
            if (section.packageId in reclaimed) {
                skipped++
                continue
            }
            val storageBytes = com.eratw.port.core.mod.ModStorageSectionCodec.encode(listOf(section))
            // 孤儿片（未激活包）绝不被本会话的值污染：载荷原样透传，CSV 段只进激活包自己的片。
            val payload = if (section.orphan) {
                storageBytes
            } else {
                ModCsvValueCodec.encode(storageBytes, byPackage[section.packageId] ?: ModCsvValueBag.EMPTY)
            }
            val chunk = PackageChunk(section.packageId, payload)
            if (section.orphan) orphan += chunk else active += chunk
        }
        if (skipped > 0) {
            logSink("mod.rt2 reclaim 跳过已释放包段 n=$skipped（减在下次存档）")
        }
        return SidecarChunkGroups(active, orphan)
    }

    override fun captureRt2Bytes(
        binding: SidecarBinding,
        activeChunks: List<PackageChunk>,
        orphanChunks: List<PackageChunk>,
    ): ByteArray {
        val base = saveService.captureBundle(
            binding,
            activeChunks,
            orphanChunks,
            activeEntityRefs = entityRefDeclarations(),
        )
        // W1-DSTATE 判据 1/3：SaveService 组装的分段原样保留，追加决策态段 + 任务态段
        // （载荷取自会话缝快照；缝缺席/载荷空 = 旧档同形，SidecarSaveBundle 的
        // 「都写或都不写」纪律）。段口径与 global 档共用 [stateSegmentsForSave]。
        return SidecarSaveBundle(
            binding = base.binding,
            registrySnapshot = base.registrySnapshot,
            entityGraphPayload = base.entityGraphPayload,
            chunks = base.chunks,
            virtualNoSnapshot = base.virtualNoSnapshot,
            stateSegments = stateSegmentsForSave(),
            entityRefDeclarationPayload = base.entityRefDeclarationPayload,
        ).encode()
    }

    /**
     * 存档抓取侧的状态尾段（槽档与 global.rt2 **同一口径、同一结构**，不为任一侧另开
     * 一套段格式）：缝未装配 = [SidecarStateSegments.EMPTY]（段都不写 = 增补前旧档逐字节
     * 同形）；缝在位 = 决策态段 + 任务态段（`SidecarSaveBundle.encode` 的「要么都写、
     * 要么都不写」）。槽档字节形状由本函数返回值决定，global 侧只是复用同一入口。
     */
    private fun stateSegmentsForSave(): SidecarStateSegments {
        val state = decisionStateProvider() ?: return SidecarStateSegments.EMPTY
        return SidecarStateSegments(state.decisionStatePayload(), state.jobStatePayload())
    }

    override fun restoreRt2(bytes: ByteArray, binding: SidecarBinding): SidecarRestoreResult =
        restoreRt2(bytes, binding, crossDevice = false)

    override fun restoreRt2(
        bytes: ByteArray,
        binding: SidecarBinding,
        crossDevice: Boolean,
    ): SidecarRestoreResult {
        val bundle = SidecarSaveBundle.decode(bytes)
        val prepared = saveService.prepareSlotRestore(
            bundle,
            binding,
            activeEntityRefs = entityRefDeclarations(),
            crossDevice = crossDevice,
        )
        if (prepared is SaveService.SlotRestorePreparation.BindingMismatch) {
            logSink(
                "mod.rt2 绑定失配，扩展状态未应用（期望=$binding 实际=${prepared.actual}）；" +
                    "以 Base 状态继续运行",
            )
            return SidecarRestoreResult(false)
        }
        val ready = prepared as SaveService.SlotRestorePreparation.Ready
        val active = activePackages()
        val sections = mergeChunkSections(bundle.chunks, active)
        val rebuilt = ModStorageStore.load(
            com.eratw.port.core.mod.ModStorageSectionCodec.encode(sections),
            knownPackages = active,
        ).remapDurableContexts(ready.remapTable)
        val decisionState = decisionStateProvider()
        val hasState = bundle.decisionStatePayload.isNotEmpty() || bundle.jobStatePayload.isNotEmpty()
        if (hasState && decisionState == null) {
            error("容器带决策/任务态段但本会话未装配决策缝，拒绝提交半恢复状态")
        }
        val decodedDecision = if (bundle.decisionStatePayload.isEmpty()) {
            null
        } else {
            DecisionStateCodec.decode(bundle.decisionStatePayload)
        }
        val decodedJob = if (bundle.jobStatePayload.isEmpty()) {
            null
        } else {
            JobSchedulerStateCodec.decode(bundle.jobStatePayload)
        }
        decodedDecision?.let { state ->
            decisionState!!.validateSeedFromSave(state.decisionSeed)
            decisionState.validateDecisionState(state)
        }
        decodedJob?.let { decisionState!!.validateJobState(it) }
        val csv = ModCsvValueCodec.mergeApplied(bundle.chunks, active)
        val csvPrepared = csvRestore?.invoke(csv, ready.entityRefDeclarations, ready.remapTable)

        // 全部可失败校验已在上方完成；这才进入唯一提交序列。
        ready.commit()
        adoptStorage(rebuilt)
        decodedDecision?.let { state ->
            decisionState!!.adoptSeedFromSave(state.decisionSeed)
            decisionState.restoreDecisionState(state)
        }
        decodedJob?.let { decisionState!!.restoreJobState(it) }
        csvPrepared?.commit()
        logSink(
            "mod.rt2 restore ok chunks=${bundle.chunks.size} " +
                "packages=${rebuilt.packages().size} active=${active.size} csv=${csv.size}",
        )
        return SidecarRestoreResult(true, csv, csvApplied = csvPrepared != null)
    }

    /**
     * global.rt2 分片抓取与槽档同构，但排除只属于 saveNN.rt2 的 durable 剧情 checkpoint。
     * GLOBAL 恢复因此不能覆盖当前槽尚未走完的剧情。
     */
    override fun captureGlobalChunks(): SidecarChunkGroups =
        captureChunks(storageProvider().globalSectionsSnapshot())

    /**
     * global.rt2 容器：走 [SaveService.captureGlobalBundle]（实体载荷恒空、虚拟 NO 恒空），
     * 再以**与槽档同源同构**的 [stateSegmentsForSave] 携带决策种子段——global 档两次恢复
     * 必须给出同一 mod 随机序列（槽档 W2-SEED 口径的 global 对齐面）。
     *
     * 段结构复用槽档口径（决策段在前、任务段在后，同一编解码、同一 `SidecarSaveBundle`
     * 容器，不为 global 另开一套格式）；加段只发生在 global 档，槽档 `saveNN.sav.rt2` 的
     * 段顺序与字节不受本改动影响（[captureRt2Bytes] 用同一入口产出同一形状）。
     *
     * 旧档兼容：缝未装配（测试/旧装配）时 [stateSegmentsForSave] 返回
     * [SidecarStateSegments.EMPTY]，容器与增补前逐字节同形；读取侧对无段旧档的回落口径见
     * [restoreGlobalRt2]。
     */
    override fun captureGlobalRt2Bytes(
        binding: SidecarBinding,
        activeChunks: List<PackageChunk>,
        orphanChunks: List<PackageChunk>,
    ): ByteArray {
        val base = saveService.captureGlobalBundle(
            binding,
            activeChunks,
            orphanChunks,
            activeEntityRefs = entityRefDeclarations(),
        )
        return SidecarSaveBundle(
            binding = base.binding,
            registrySnapshot = base.registrySnapshot,
            entityGraphPayload = base.entityGraphPayload,
            chunks = base.chunks,
            virtualNoSnapshot = base.virtualNoSnapshot,
            stateSegments = stateSegmentsForSave(),
            entityRefDeclarationPayload = base.entityRefDeclarationPayload,
        ).encode()
    }

    /**
     * LOADGLOBAL 交还：[SaveService.restoreGlobalBundle] 只验绑定与 global 形状，分片在此
     * 重建容器并经 [adoptStorage] 交还——重绑链（`ModRuntimeHost.rebindStorage` →
     * `ModContextImpl.rebindStorage`）让 mod 侧 `context.storage` 立即可见（RT2 D 车已通）。
     *
     * 决策种子段（与槽档同一 [SidecarStateSegments] 结构）在此按槽档同一采纳序恢复：只取
     * 段内 `decisionSeed` 交给 [ModDecisionJobState.adoptSeedFromSave]——复用其「与当前种子
     * 相等 = no-op」短路，保证重复 LOADGLOBAL 不重复播种、随机流续接而非回卷。决策态/任务态
     * 本身**不由 LOADGLOBAL 回灌**（它们的域是槽档；global 只对齐种子），任务态段随同一段
     * 结构随行但不在此消费。
     *
     * 旧档兼容：增补前的 global 档无状态尾段（`decode()` 回落 [SidecarStateSegments.EMPTY]，
     * 见 `SidecarSaveBundle.decode`），此处即为「无种子可采纳」：不抛、不拒载，种子保持装配
     * 时的值继续运行；缝未装配却读到带段的新档只上警告面，不影响分片交还。
     *
     * 恢复完成安全点（ModDX-4 RT2）：成功路径以 [markGlobalRestoreComplete] 收尾——容器重绑
     * （[adoptStorage]）与决策种子采纳全部落定后才触发，此后才可读恢复态；绑定失配走
     * `BindingMismatch` 返回 false、解码或编解码异常原样上抛（由 LOADGLOBAL 缝的宿主收口折
     * 警告，`FileSystemOps.restoreGlobalSidecarIfWired` 整段 catch），两条路径都到不了安全点
     * （fail-closed）。包版本对账是否接在该安全点上 = 组长裁决（本波只立点不接线）。
     */
    override fun restoreGlobalRt2(bytes: ByteArray, binding: SidecarBinding): Boolean {
        val bundle = SidecarSaveBundle.decode(bytes)
        val prepared = saveService.prepareGlobalRestore(
            bundle,
            binding,
            activeEntityRefs = entityRefDeclarations(),
        )
        if (prepared is SaveService.GlobalRestorePreparation.BindingMismatch) {
            logSink(
                "mod.global.rt2 绑定失配，全局扩展状态未应用（期望=$binding 实际=${prepared.actual}）；" +
                    "以 Base 状态继续运行",
            )
            return false
        }
        val ready = prepared as SaveService.GlobalRestorePreparation.Ready
        val active = activePackages()
        val sections = mergeChunkSections(ready.chunks, active)
        val rebuilt = ModStorageStore.loadGlobal(
            com.eratw.port.core.mod.ModStorageSectionCodec.encode(sections),
            knownPackages = active,
            slotStore = storageProvider(),
        )
        val decisionState = decisionStateProvider()
        val decodedDecision = if (bundle.decisionStatePayload.isEmpty()) {
            null
        } else {
            DecisionStateCodec.decode(bundle.decisionStatePayload)
        }
        if (decodedDecision != null && decisionState == null) {
            error("global.rt2 带决策种子段但本会话未装配决策缝，拒绝提交半恢复状态")
        }
        decodedDecision?.let { decisionState!!.validateSeedFromSave(it.decisionSeed) }

        ready.commit()
        adoptStorage(rebuilt)
        decodedDecision?.let { decisionState!!.adoptSeedFromSave(it.decisionSeed) }
        logSink(
            "mod.global.rt2 restore ok chunks=${ready.chunks.size} " +
                "packages=${rebuilt.packages().size} active=${active.size}",
        )
        markGlobalRestoreComplete(rebuilt, ready.chunks.size, logSink)
        return true
    }


    override fun warn(message: String) {
        logSink("mod.rt2 warn: $message")
    }
}


/** 槽档/全局分片共用的「载荷 → 存储段」解码（restoreRt2 与 restoreGlobalRt2 同形）。 */
private fun mergeChunkSections(
    chunks: List<PackageChunk>,
    active: Set<String>,
) = chunks.flatMap { chunk ->
    com.eratw.port.core.mod.ModStorageSectionCodec.decode(
        ModCsvValueCodec.decode(chunk.payload).storage,
        active,
    )
}

/**
 * global.rt2 恢复完成安全点（ModDX-4 RT2）：[restoreGlobalRt2] 成功路径的**最后一个语句**，
 * 容器重绑（[adoptStorage]）与决策种子采纳都已落定、此后不再有恢复期改写——外部读恢复态
 * 只允许从这个序列点起算。失败 / 中断路径到不了这里（fail-closed）：绑定失配返回 false；
 * 解码 / 编解码异常原样上抛，由 LOADGLOBAL 缝的宿主收口折成警告（
 * `FileSystemOps.restoreGlobalSidecarIfWired` 整段 catch，FileSystemOps.kt:966-984）——
 * 安全点没触发 = 恢复没完成，不存在「半恢复也算完成」的口径。
 *
 * ModDX2-A 的包版本对账（`reconcilePackageUpgrades`）只挂槽档读档末尾
 * （[ModRuntimeSession.notifySaveLoaded] 末尾），不在 global 缝触发；若组长裁决 global
 * 恢复需要独立对账缝，接线落点就是本函数（本波只立点不接线）。取证结论：LOADGLOBAL 确实
 * 会用 SAVEGLOBAL 时刻的记账值覆盖 per-package `__eratw.pkgVersion`（MST1 编解码不滤保留键：
 * ModStorageSection.kt:87-106 与 133-147；`ModStorageStore.load` 整表回灌：ModStorageStore.kt:190；
 * 换容器：本文件 restoreGlobalRt2 的 [adoptStorage] 调用），是否补对账由组长裁定。
 */
private fun markGlobalRestoreComplete(
    rebuilt: ModStorageStore,
    chunkCount: Int,
    logSink: (String) -> Unit,
) {
    val userKeys = rebuilt.sectionsSnapshot().sumOf { section ->
        section.entries.keys.count { !it.startsWith(MOD_STORAGE_RESERVED_KEY_PREFIX) }
    }
    logSink(
        "mod.global.rt2 restore complete chunks=$chunkCount " +
            "packages=${rebuilt.packages().size} " +
            "keys=$userKeys",
    )
}
