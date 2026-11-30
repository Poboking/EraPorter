package com.eratw.port.android

import com.eratw.port.core.entity.EntityKernel
import com.eratw.port.core.entity.ICharaSlotProjector
import com.eratw.port.core.entity.IEntityKernel
import com.eratw.port.core.mod.ActionExecutionOutcome
import com.eratw.port.core.mod.DecisionPipeline
import com.eratw.port.core.mod.DecisionState
import com.eratw.port.core.mod.DecisionStateCodec
import com.eratw.port.core.mod.JobSchedulerSnapshot
import com.eratw.port.core.mod.JobSchedulerStateCodec
import com.eratw.port.core.mod.ModRuntimeHost
import com.eratw.port.core.proc.DatingForensics
import com.eratw.port.core.vars.VariableStore
import com.eratw.port.modapi.ActionSelectionContext
import com.eratw.port.modapi.EntityId
import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.GameTime
import com.eratw.port.modapi.InteractionContext
import com.eratw.port.modapi.NestedArbitrationCapable
import com.eratw.port.modapi.NestedDecisionDriver
import com.eratw.port.modapi.ReservationKey
/**
 * 会话级决策/任务态缝（W1-DSTATE 判据 1/3/5 的抓取与回灌落点）：决策管线 + 陈旧预留
 * 存活谓词 + 任务态并集/拆分。独立成类（而非 ModRuntimeSession 的成员）是 detekt
 * TooManyFunctions 的源头修法；全部状态挂实例，无静态可变全局（铁律 4）。
 *
 * 抓取落在存档抓取路径（[ModSidecarStoragePort.captureRt2Bytes] ← SAVEGAME 容器物化点）、
 * 回灌落在读档缝（restoreRt2）——为什么不在 shutdown 的论证见 [ModRuntimeAssembly] 类头
 * W1-DSTATE 节。写者与读者都在 VM 线程（存档/读档与页边界同线程模型），无并发恢复面。
 */
internal class ModDecisionJobState(
    /** 本会话决策管线（判据 2 的产物；测试据此跑仲裁造非平凡决策态，生产主执行不经过它）。 */
    val pipeline: DecisionPipeline,
    private val host: ModRuntimeHost,
    /**
     * 现读会话激活集（不是装配期快照）：正常装配路径返回的集合与装配期 `activePackageIds`
     * 逐位相同；晚期重装成功后由 `ModRuntimeSession.activePackages` 并入重装包，任务态并集与
     * 回灌的遍历面因此也看得见它（Lane LA 判据 1）。
     */
    private val activePackages: () -> Set<String>,
    private val logSink: (String) -> Unit,
    private val reservationAlive: (ReservationKey) -> Boolean,
) {

    /** 恢复回灌读数：最近一次被回收的陈旧预留键数（测试/取证用）。 */
    var lastStaleReservationDrops: Int = 0
        private set

    /**
     * 决策态段载荷（存档抓取路径调）：容器级一份的 `DecisionStateCodec` VERSION 2 字节。
     */
    fun decisionStatePayload(): ByteArray = DecisionStateCodec.encode(pipeline.snapshotState())

    /**
     * 任务态段载荷（存档抓取路径调）：会话共享调度器的单份快照，静态槽含全链声明，动态
     * 实例与序号表只保留活跃包，`JobSchedulerStateCodec` VERSION 2 字节。无活跃 mod =
     * 空表快照照编（确定性字节）。
     */
    fun jobStatePayload(): ByteArray = JobSchedulerStateCodec.encode(mergedJobSnapshot())

    /**
     * 档内种子采纳序（W2-SEED 判据 2「种子随档」；restoreDecisionState 的前置步）：
     * 档内决策段种子与管线当前种子相等 = 原相等闸放行路径（不供给，no-op）；不等 =
     * 走 [DecisionPipeline.supplySeed] 受控供给（一次性 + 仅未消费状态，fail-closed——
     * 已消费会话里换档重载被点名拒绝，判据 4 的保持面）并上日志面留痕（不静默）。
     *
     * 为什么供给序在这里而不是装配期：attach 早于存档选择（GameHost 装配序），档内段
     * 只在 LOADGAME 读档缝可读（FileSystemOps restoreSidecarIfWired），「先读段后建管线」
     * 不可行 ⇒ 管线构造后受控供给是唯一不动 GameHost/GameSession 的落点。
     *
     * @throws IllegalArgumentException supplySeed 的 fail-closed（一次性 / 已消费）
     */
    fun adoptSeedFromSave(payloadSeed: Long) {
        if (payloadSeed == pipeline.currentDecisionSeed) return
        val before = pipeline.currentDecisionSeed
        pipeline.supplySeed(payloadSeed)
        // §21.6：mod 随机派生种子跟着换（换种子 = 从头重放，见 ModRandomApi 的 v1 口径）。
        // 必须在 supplySeed 成功之后：供给被拒（已消费会话）时不动随机流，保持 fail-closed 原子性。
        host.adoptRandomSeed(payloadSeed)
        logSink("mod.rt2 决策种子随档采纳 seed=$payloadSeed（原装配种子=$before）")
    }

    /** 纯预检：档内种子可否采纳；不写管线与宿主随机流。 */
    fun validateSeedFromSave(payloadSeed: Long) {
        if (payloadSeed != pipeline.currentDecisionSeed) pipeline.validateSeedSupply(payloadSeed)
    }

    /** 纯预检：按提交后的目标种子验证决策态，不消费/不清空任何状态。 */
    fun validateDecisionState(state: DecisionState) {
        if (state.decisionSeed != pipeline.currentDecisionSeed) pipeline.validateSeedSupply(state.decisionSeed)
        pipeline.validateRestoreState(
            if (state.decisionSeed == pipeline.currentDecisionSeed) {
                state
            } else {
                state.copy(decisionSeed = pipeline.currentDecisionSeed)
            },
        )
    }

    /** 纯预检共享任务调度器可恢复的活跃包任务态；无活跃包时不写调度器。 */
    fun validateJobState(snapshot: JobSchedulerSnapshot) {
        if (activePackages().isEmpty()) return
        host.jobScheduler.validateRestore(activeJobSnapshot(snapshot))
    }

    /**
     * 决策态回灌（读档缝调，判据 3）：陈旧预留按宿主谓词过滤并留痕（增补 B 口径——
     * 不静默）。种子不符 / 快照畸形 = fail-closed 原样抛（读档缝的既有 catch 收进警告，
     * 「恢复中途失败」不吞）。
     */
    fun restoreDecisionState(state: DecisionState) {
        val report = pipeline.restoreState(state, reservationAlive)
        lastStaleReservationDrops = report.droppedStaleReservations.size
        if (report.droppedStaleReservations.isNotEmpty()) {
            logSink(
                "mod.rt2 决策态陈旧预留回收 dropped=${report.droppedStaleReservations.size} " +
                    "keys=" + report.droppedStaleReservations.joinToString(",") { "${it.kind}/${it.key}" },
            )
        }
    }

    /**
     * 任务态回灌（读档缝调）：全链静态槽保留，动态实例与序号表只采纳活跃包，一次覆盖共享
     * 调度器。非活跃包没有可回灌的运行期宿主，其动态条目仍按既有语义丢弃。
     */
    fun restoreJobState(snapshot: JobSchedulerSnapshot) {
        if (activePackages().isEmpty()) return
        host.jobScheduler.restore(activeJobSnapshot(snapshot))
    }

    /** 共享任务态只保留活跃包的动态实例与序号，避免跨包重复或恢复已卸载包的实例。 */
    private fun activeJobSnapshot(snapshot: JobSchedulerSnapshot): JobSchedulerSnapshot {
        val active = activePackages()
        return JobSchedulerSnapshot(
            nextFireDays = snapshot.nextFireDays,
            instances = snapshot.instances.filter { it.packageId in active },
            nextSeqByTemplate = snapshot.nextSeqByTemplate.filterKeys { it.substringBefore("::") in active },
        )
    }

    /** 会话只有一份共享任务态；静态槽含全链声明，动态实例按活跃包过滤。 */
    private fun mergedJobSnapshot(): JobSchedulerSnapshot {
        if (activePackages().isEmpty()) return JobSchedulerSnapshot()
        return activeJobSnapshot(host.jobScheduler.snapshot())
    }
}

/**
 * 会话级仲裁外轮缝（W2-ARDRV 判据 1/2，CONTRACT-RT2-ARDRV）：管线已注入（W1-DSTATE）但
 * 外轮没有生产触发点、嵌套仲裁驱动没有宿主实现 —— 本类补这两个缝（后者按能力注入
 * [NestedArbitrationCapable]，不认具体载体类）；
 * [DecisionPipeline] 执行内核零改动（`run` 公开面已存在，core DecisionPipeline.kt:463）。
 * 独立成类是 ModRuntimeSession 函数数与构造签名的源头修法，手法与 [ModDecisionJobState] 同源。
 *
 * ## 外轮（判据 1）
 *
 * [runOuterRound] 由 [ModRuntimeSession.onTurnBoundary] 在页边界**只调一次**（2026-10-31
 * 真机 OOM 先例的频率纪律：不许每帧轮询）；域序 = [outerDomains] 的载体自声明序（按包名
 * 升序拼接、去重保序，确定性），域内候选序 = 管线自有的链接序 + 注册序（§21.3）。
 * 无候选域由管线自身完全旁路（不执行处理器、不建预留、不记账，决策态零变化），宿主侧
 * 不留读数；有产出的轮留一行日志读数（取证面，非玩家可见文案）。handler / provider /
 * 约束异常由管线隔离进报告（§21.3 失败语义），报告 failures 由本类逐条上日志面（宿主
 * 报告消费义务，与 onTurnBoundary 对相位/任务报告的同款义务同源）；管线自身的 fail-closed
 * 越界异常在此再兜一层，绝不把异常抛回页边界。
 *
 * ## 嵌套轮（判据 2）
 *
 * [resolveNested] 是宿主注入 [NestedDecisionDriver] 的实现体：外轮胜者 handler
 * 执行期间（预留仍 held）驱动**同一管线**再跑一轮，同键候选吃 RESERVATION_CONFLICT
 * （引擎唯一给出该原因码的路径；core DecisionPipelineTest 用例 12 同形状）。metadata
 * 透传，游戏日现读（与页边界同一 DAY 读数源），相位恒空串（与 onTurnBoundary 的空相位
 * 裁定同源——TIME→phase 无权威映射，见 [ModRuntimeAssembly] 类头「单一时间源」节）。
 * held 预留语义不变：外轮的 `finally` 释放照旧，嵌套轮只读 held 集合，不增删。
 *
 * DECISION 域诊断已由管线经既有消费者缝（诊断读者）推送：REJECTED / FAILED 上日志面、
 * OK / SKIPPED 静默入环——本类不重复记诊断（判据 4）。全部状态挂实例，无静态可变全局
 * （铁律 4）；调用方与写者都在 VM 线程（页边界 / 胜者 handler 执行期），无并发恢复面。
 */
internal class ModArbitrationRound(
    /** 本会话决策管线（嵌套仲裁复用同一实例，判据 2「held 预留语义不变」的前提）。 */
    private val pipeline: DecisionPipeline,
    /** 外轮域清单（确定性声明序；生产 = 本会话载体自声明的域去重保序，无声明 = 空表 = 旁路）。 */
    private val outerDomains: List<String>,
    /** 游戏日现读源（嵌套轮时间快照用；抛异常 = 读数失败，由 [readDayOrBypass] 旁路）。 */
    private val readDay: () -> Long,
    private val logSink: (String) -> Unit,
) {

    /** 页边界外轮（判据 1；每边界只调一次，本函数保证不抛）。 */
    fun runOuterRound(day: Long) {
        for (domain in outerDomains) {
            runDomainRound(domain, GameTime(day, PHASE_UNSPECIFIED), metadata = emptyMap())
        }
    }

    /** 嵌套解析轮（判据 2；[NestedDecisionDriver] 的宿主实现体，保证不抛）。 */
    fun resolveNested(domain: String, metadata: Map<String, String>) {
        val day = readDayOrBypass() ?: return
        runDomainRound(domain, GameTime(day, PHASE_UNSPECIFIED), metadata)
    }

    /**
     * 给声明了 [NestedArbitrationCapable] 的载体实例注入嵌套仲裁 driver（[resolveNested] 的
     * 实例级宿主缝）。
     *
     * 装配期装载成功包与晚期回滚态重装成功分支共用：重装换了新实例（载体注册表每次
     * `newMod()` 现造），实例级 driver 必须跟着补注入，否则重装包的嵌套轮永远走「未注入 =
     * 跳过」的降级口径（Lane LA 判据 2）。能力面取自 mod-api 的窄契约，宿主不认具体业务类
     * （W2-2D：app 生产源集对业务实现 0 import，另由 :mod-registry 的 implementation 编译期兜底）。
     *
     * 幂等：同一实例重复调用 = 覆写成绑定同一 round 的等价 driver（无状态、不累积、不失效）；
     * 未声明该能力 = no-op。调用方只在装载**成功**分支调用（失败实例不持有运行期缝）。
     */
    fun injectDecisionDriver(mod: EraMod) {
        val capable = mod as? NestedArbitrationCapable ?: return
        capable.bindDecisionDriver(
            NestedDecisionDriver { domain, metadata -> resolveNested(domain, metadata) },
        )
    }

    /**
     * 游戏日现读旁路（与页边界②步同源同判据）：读数失败留痕并跳过本轮仲裁（不抛、
     * 不发明兜底值——0 是「游戏日第 0 天」的真读数，不能拿它当失败哨兵）。
     */
    private fun readDayOrBypass(): Long? = try {
        readDay()
    } catch (expected: Throwable) {
        logSink("mod.arbitration DAY 读数失败，仲裁旁路：${expected.javaClass.simpleName}: ${expected.message}")
        null
    }

    private fun runDomainRound(domain: String, time: GameTime, metadata: Map<String, String>) {
        val report = try {
            pipeline.run(ActionSelectionContext(domain, time, metadata = metadata))
        } catch (expected: Throwable) {
            logSink(
                "mod.arbitration domain=$domain 仲裁异常已隔离（边界不中断）：" +
                    "${expected.javaClass.simpleName}: ${expected.message}",
            )
            return
        }
        for (failure in report.failures) {
            logSink(
                "mod.arbitration domain=$domain 失败已隔离 pkg=${failure.packageId} " +
                    "key=${failure.key} ${failure.cause.javaClass.simpleName}: ${failure.cause.message}",
            )
        }
        if (report.outcome != ActionExecutionOutcome.NONE) {
            logSink(
                "mod.arbitration day=${time.day} domain=$domain outcome=${report.outcome.name} " +
                    "pkg=${report.chosenPackageId ?: "-"} chosen=${report.chosen?.candidateKey ?: "-"}",
            )
        }
    }

    private companion object {
        /** 相位恒空串 = onTurnBoundary 同款裁定（TIME→phase 无权威映射，不发明）。 */
        const val PHASE_UNSPECIFIED: String = ""
    }
}

/**
 * 回合级交互的一帧 witness frame 读数（ModDX-4 M4 判据 1；独立成类手法与 [ModArbitrationRound]
 * 同源——[ModRuntimeSession] 函数数被 detekt 钉住）。全部状态挂实例，无静态可变全局（铁律 4）。
 *
 * ## witness 语义与读数源取证
 *
 * witness = 与当前 TARGET **同位置**的其他角色（升序角色号，不含 TARGET 本身）：
 *
 * - 位置读数源 = `CFLAG:<角色号>:300`（`現在位置` 元素号，MAPID 语义；语料锚
 *   `AutoConst_CFLAG.ERH:90`，生产先例 `DatingForensics.kt:162` 常量单源复用 + `:237` 读法）；
 * - TARGET 锚 = 全局变量 `TARGET` 0 号元素（`BuiltinSymbols.kt:176` INT 全局；读法与
 *   本文件 `readGlobalInt` 同款——`charaPointer` 是 core-vm internal，app 侧只能走变量层读）；
 * - 角色枚举 = `store.characters.count`（`DatingForensics.kt:202` 先例）。
 *
 * ## 裁定（诚实口径）
 *
 * - 「已启用包相关角色」过滤：引擎没有「角色行号 → 所属包」的权威直读；唯一干净的
 *   角色↔包归属缝是扩展实体投射（[ICharaSlotProjector.entityAt]，EntityId 内嵌
 *   pkgShortId）。本读数把**已投射实体**的身份放进 context 的 `targets` / `primaryTarget`
 *   （包过滤由作者面自查），同位置在场者的**全量角色号清单**进 metadata `witness`——
 *   不做引擎侧强过滤，避免把「实体覆盖面只到 mod 自建角色」伪装成全体判据。
 * - 锚 = TARGET；TARGET 无效（读不到 / <0 / 越界）⇒ witness 空清单、metadata `target=-1`
 *   如实透传，**仍照常派发**（回合级触发不因无锚缺席）。「或会话活动角色」替代锚不发明
 *   （PLAYER / MASTER 各有所指，无权威单一读法）。
 * - 全部读数 [runCatching]（取证面：读数失败 = 该字段缺席/空清单，不抛、不写、不发明
 *   兜底值——与 `datingForensics` 同形；页边界绝不因读数中断）。
 */
internal class ModWitnessFrameReader(private val store: VariableStore) {

    /** 读一帧并就地构建回合级 [InteractionContext]（`ModInteractionWire.runTurnFrame` 消费）。 */
    fun readContext(): InteractionContext {
        val day = read { store.readInt(DAY_VAR, longArrayOf(0L)) }
        val charaCount = runCatching { store.characters.count }.getOrDefault(0)
        val target = read { store.readInt(TARGET_VAR, longArrayOf(0L)) } ?: -1L
        val targetValid = target in 0 until charaCount
        val targetPos = if (targetValid) cflagPosition(target) else null
        val witnesses = if (targetValid && targetPos != null) {
            (0L until charaCount.toLong()).filter { it != target && cflagPosition(it) == targetPos }
        } else {
            emptyList()
        }
        val projector = store.charaSlotProjector
        fun entityOf(chara: Long): EntityId? =
            projector?.entityAt(chara.toInt())?.takeIf { it != 0L }?.let(::EntityId)
        val metadata = buildMap {
            day?.let { put(ModInteractionWire.DAY_KEY, it.toString()) }
            put(ModInteractionWire.TARGET_KEY, target.toString())
            targetPos?.let { put(ModInteractionWire.TARGET_POS_KEY, it.toString()) }
            put(ModInteractionWire.WITNESS_KEY, witnesses.joinToString(","))
            put(ModInteractionWire.WITNESS_COUNT_KEY, witnesses.size.toString())
        }
        return InteractionContext(
            interactionId = ModInteractionWire.TURN_INTERACTION_ID,
            // 引擎侧没有「玩家角色」的扩展实体身份可传（EntityId 是 pkgShortId+generation+
            // handleSlot 打包值，不是 chara 行号）——与输入触发同款只能 NULL。
            actor = EntityId.NULL,
            targets = witnesses.mapNotNull(::entityOf),
            primaryTarget = entityOf(target),
            metadata = metadata,
        )
    }

    /** `CFLAG:<角色>:現在位置` 读数；读不到 = null（不发明兜底值）。 */
    private fun cflagPosition(chara: Long): Long? =
        read { store.readInt("CFLAG", longArrayOf(chara, DatingForensics.CFLAG_POSITION)) }

    private inline fun <T> read(block: () -> T): T? = runCatching(block).getOrNull()

    private companion object {
        /** 全局变量名：边界游戏日（与 [ModRuntimeSession] 页边界 ② 同一读数源）。 */
        const val DAY_VAR: String = "DAY"

        /** 全局变量名：当前互动对象角色号（`BuiltinSymbols.kt:176` INT 全局）。 */
        const val TARGET_VAR: String = "TARGET"
    }
}

/** W2-ARDRV 嵌套轮的日读变量名（与 ModRuntimeSession 的 DAY 读数同源同判据）。 */
private const val MOD_DAY_VAR_NAME: String = "DAY"

/**
 * W2-ARDRV 的会话级仲裁缝绑定（CONTRACT-RT2-ARDRV 判据 1/2）：建 [ModArbitrationRound]
 * 外轮缝（后期装配而非 ModRuntimeSession 构造参数——构造签名被 detekt baseline 的
 * LongParameterList 条目钉住，新增构造参数 = 结构性新 ID）+ 给装载成功、且声明了
 * [NestedArbitrationCapable] 的载体实例注入宿主 driver（app 持实例，载体模式；业务面零改动，
 * W2-2D 起宿主不认具体业务类）。install 报告 active=false 的包注册项已被 revoke，注入无
 * 消费点，跳过。无状态纯过程。
 *
 * 外轮域表 = 本会话载体自声明（[ModCapabilityProbe.collectOuterRoundDomains]，按 packageId
 * 升序遍历去重保序）：**没有任何载体声明就是空表 ⇒ 外轮完全旁路**，正合「无候选 = 旁路」语义；
 * 宿主不再替 mod 发明业务节拍（旧的生产硬编码域已随 W2-2D 删除）。
 */
internal fun bindArbitrationSeam(
    session: ModRuntimeSession,
    pipeline: DecisionPipeline,
    store: VariableStore,
    providers: List<Pair<String, EraMod>>,
    logSink: (String) -> Unit,
) {
    val arbitration = ModArbitrationRound(
        pipeline = pipeline,
        outerDomains = ModCapabilityProbe.collectOuterRoundDomains(providers),
        // 嵌套轮的游戏日现读（与页边界②步同源同判据）；读数失败由 ModArbitrationRound
        // 的 readDayOrBypass 统一旁路留痕（本 lambda 只负责真读数，不吞异常）。
        readDay = { store.readInt(MOD_DAY_VAR_NAME, longArrayOf(0L)) },
        logSink = logSink,
    )
    session.arbitrationRound = arbitration
    for ((_, mod) in providers) arbitration.injectDecisionDriver(mod)
}

/**
 * 陈旧预留存活判定谓词（W1-DSTATE 判据 3，增补 B 口径）：mod-api `ActionApi.kt` 的
 * 「chara:<entityId> 预留即占槽」约定 ⇒ kind=chara 按内核 `exists` 判实体存活（key 不是
 * 实体 id 串 = 判死回收，宁可误杀不可留悬空锁）；其余 kind 宿主无判定依据，原样保留
 * 不新造语义。纯函数工厂，无静态可变全局。
 *
 * kind 单源 = mod-api `ReservationKey.KIND_CHARA`（v23 起；作者侧用
 * `ReservationKey.forChara(entityId)` 构造同形键），本地不再复写 `"chara"` 字面量。
 * key = [com.eratw.port.modapi.EntityId] 的 raw 十进制串，与 `EntityKernel.slotOf` 全位域
 * 比对（EntityKernel.kt:216-228）逐位对应；claim 端到端由 `ModFin2CharaClaimTest` 钉死。
 */
internal fun charaReservationAlive(kernel: IEntityKernel): (ReservationKey) -> Boolean = { key ->
    if (key.kind == ReservationKey.KIND_CHARA) {
        key.key.toLongOrNull()?.let(kernel::exists) == true
    } else {
        true
    }
}

// ---------------------------------------------------------------------------
// M5-4 刀 2：chara 路由供给缝（CONTRACT-RT2-M54IMPL2 判据 1/2/5/6）。置于文件顶层
// 私有作用域与 regbin helper 组同区：object 内函数数已贴 detekt TooManyFunctions 阈值
// （regbin helper 组既有注释的同一口径），源头修法同源；均为无状态纯过程。
// ---------------------------------------------------------------------------
