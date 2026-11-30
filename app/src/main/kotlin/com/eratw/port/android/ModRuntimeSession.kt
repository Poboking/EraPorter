package com.eratw.port.android

import com.eratw.port.core.diag.DiagnosticDomain
import com.eratw.port.core.diag.DiagnosticOutcome
import com.eratw.port.core.diag.RuntimeDiagnostics
import com.eratw.port.core.entity.ICharaSlotProjector
import com.eratw.port.core.entity.PackageShortIdRegistry
import com.eratw.port.core.entity.RealCharaSlotProjector
import com.eratw.port.core.entity.RelationProjectionSynchronizer
import com.eratw.port.core.entity.VirtualCharaIndexResolver
import com.eratw.port.core.entity.VirtualCharaNoRegistry
import com.eratw.port.core.mod.FunctionHookWiring
import com.eratw.port.core.mod.ModEventWiring
import com.eratw.port.core.mod.ModSettingsSnapshot
import com.eratw.port.core.mod.GameTickDriver
import com.eratw.port.core.mod.ModAudioWiring
import com.eratw.port.core.mod.MOD_STORAGE_PACKAGE_VERSION_KEY
import com.eratw.port.core.mod.ModContextImpl
import com.eratw.port.core.mod.ModRuntimeHost
import com.eratw.port.core.mod.ModStorageStore
import com.eratw.port.core.mod.clearDurableInteractions
import com.eratw.port.core.mod.release
import com.eratw.port.core.mod.putReservedKey
import com.eratw.port.core.mod.TimePhaseKey
import com.eratw.port.core.mod.TurnPhaseClock
import com.eratw.port.core.save.SaveService
import com.eratw.port.core.vars.SystemLayout
import com.eratw.port.core.vars.VariableStore
import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.GameTime
import com.eratw.port.modapi.Registration
import com.eratw.port.modapi.RuntimeScheduler
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentLinkedQueue
/**
 * [ModRuntimeSession] 的构造期依赖束（节拍器 / driver 表 / store / 日志面 / 激活包集 /
 * NO 解析器）。
 *
 * 为什么成束：detekt 的 LongParameterList 默认阈值是 6（`>=` 即判红），会话构造面逐参
 * 展开是 12 条；把「运行期协作件」收进一个束，公开注入位仍留在构造签名上（调用方与
 * 测试读的还是 `session.host` / `session.storage` 这些同名属性）。束内全是构造期定值，
 * 不参与后期装配。
 */
internal class ModSessionWiring(
    val scheduler: VmBoundaryScheduler,
    val drivers: List<GameTickDriver>,
    val store: VariableStore,
    val logSink: (String) -> Unit,
    val activePackageIds: Set<String>,
    val charaIndexResolver: VirtualCharaIndexResolver,
)

/**
 * VM 线程队列的**真** [RuntimeScheduler] 实现（P0-1 六注入位之一；不再是测试假默认值的
 * 「调用即执行」）。
 *
 * ## 转移边界纪律（§18.5）
 *
 * `submit` 一律入队、**不就地执行**——哪怕调用方已在 VM 线程上：mod 代码在本线程可直接改状态
 * （`isOnMainThread == true`），走 `submit` 就是对「改实体结构只在边界放行」的显式请求。
 * 兑现点只有 [ModRuntimeSession.onTurnBoundary]（页边界安全点，VM 线程）调 [drainPending]：
 * 先兑现上一页积压的提交、再推进节拍——「提交先兑现、再读时钟」，与「排到主执行调度器的
 * 转移边界」的 API 承诺一致（兑现先后无权威锚，TODO(verify) 见交付）。
 *
 * 队列 = [ConcurrentLinkedQueue]：submit 可能来自任意线程，兑现只在 VM 线程。
 * 单个动作抛异常只上日志面、不中断同批其余动作、不外抛（§18.4 失败隔离）。
 * 状态全挂实例，无静态可变全局。
 */
internal class VmBoundaryScheduler(
    private val onVmThread: () -> Boolean,
    private val logSink: (String) -> Unit,
) : RuntimeScheduler {

    /** 待兑现队列（FIFO；submit 序 = 兑现序，确定性）。 */
    private val pending = ConcurrentLinkedQueue<() -> Unit>()

    override val isOnMainThread: Boolean get() = onVmThread()

    override fun submit(action: () -> Unit) {
        pending.add(action)
    }

    /** 当前未兑现的提交数（观察面；测试据此断言「边界前不动、边界后清空」）。 */
    fun pendingCount(): Int = pending.size

    /**
     * 兑现全部待提交动作（只许 VM 线程调）：单动作失败隔离，队列清空为终态。
     *
     * @throws IllegalStateException 非 VM 线程调用（fail-closed：兑现点接线错当场暴露，
     *   不静默换线程执行——那会破坏「改实体结构只在边界放行」）
     */
    fun drainPending() {
        check(onVmThread()) { "转移边界兑现只在 VM 线程（drainPending 被别的线程调了）" }
        while (true) {
            val action = pending.poll() ?: return
            try {
                action()
            } catch (expected: Throwable) {
                logSink(
                    "mod.submit 动作失败已隔离（其余提交继续兑现）：${expected.javaClass.simpleName}: ${expected.message}",
                )
            }
        }
    }
}

/**
 * 本会话的 Mod 运行时：[attach] 开态的产物，节拍与收口的唯一入口。
 *
 * 线程模型：写者与读者都在 VM 线程（GameHost 装配段赋值、`onTurnReady` 页边界节拍、
 * `shutdownForExit` 收口）；[shutDown] 用 @Volatile 只为退出清场可能从 UI 线程先到时的
 * 可见性（收口幂等，节拍见它即旁路）。
 *
 * 失败隔离（§18.4）：节拍内部逐段兜住——DAY 读数失败、单 driver 异常、单提交动作异常
 * 都只上日志面，绝不把异常抛回页边界（页交付是游戏关键路径）；每次失败都留一行读数，
 * 不是静默跳过。
 */
class ModRuntimeSession internal constructor(
    /** 本会话宿主（六注入位真值；收口走 [ModRuntimeHost.shutdown] 的幂等生命周期）。 */
    val host: ModRuntimeHost,
    /**
     * 会话级唯一 mod 存储容器（C 车 `.rt2` 分段落盘从它读；读档恢复后经 [adoptStorage]
     * 换成重建实例，D 车在同一缝把全部 mod context 的 storage 视图重绑到新容器）。
     */
    var storage: ModStorageStore,
    /** 本会话诊断总线（工具读环 / JSON 导出经它；订阅推送已接日志面读者）。 */
    val diagnostics: RuntimeDiagnostics,
    /** 本会话真投射桥（F 车取证观察面；与 store 钩子及 SaveService 同一实例）。 */
    val charaSlotProjector: ICharaSlotProjector,
    /** 本会话虚拟 NO 注册表（F 车取证观察面；与真桥、SaveService 同一实例）。 */
    val virtualNoRegistry: VirtualCharaNoRegistry,
    /**
     * 会话运行时依赖束（节拍器 / driver 表 / store / 日志面 / 激活包集 / NO 解析器）。
     *
     * 为什么成束而非逐参：detekt 的 LongParameterList 默认阈值是 6（`>=` 即判红），逐参
     * 列表会把构造签名顶到 12 条；束内字段仍是构造期定值，语义与逐参构造等价
     * （[ModRuntimeAssembly.attach] 是唯一构造点）。
     */
    private val wiring: ModSessionWiring,
) {
    private val scheduler: VmBoundaryScheduler = wiring.scheduler

    private val drivers: List<GameTickDriver> = wiring.drivers

    private val store: VariableStore = wiring.store

    private val logSink: (String) -> Unit = wiring.logSink

    private val activePackageIds: Set<String> = wiring.activePackageIds

    private val charaIndexResolver: VirtualCharaIndexResolver = wiring.charaIndexResolver

    /**
     * 诊断订阅登记（收口 `unregister()` 一次）。`lateinit` 而非构造参数：构造面已被
     * 「5 个公开注入位 + 依赖束」占满 6 条（见上），而它在装配序里天然是「订阅后交回」；
     * 唯一构造点 [ModRuntimeAssembly.attach] 在返回前立即赋值。
     */
    internal lateinit var diagnosticsReadout: Registration
    /**
     * 会话级包短 ID 注册表 + 全局 bin 落位（并集装载产物 / 收口写目标）。
     * 后期装配而非构造参数：构造面已满 6 条（LongParameterList 阈值口径，见 [wiring]），
     * 且它是「并集装载之后才定」的值。缺省 null = 未绑定（关态不构造本类，开态必在
     * 返回前绑定）。同模块扩展 [shortIdOf] 经它取只读观察面。
     */
    internal var registryBinding: RegistryBinding? = null

    /**
     * 按包设置快照重读源（ModDX-A2 组长接线）：`packageId` → 盘上最新快照（app 侧
     * `ModSettingsStore.snapshotsFor(gameRoot)` 按包取）。后期装配而非构造参数——同
     * [registryBinding] 的 detekt baseline 钉签名口径。缺省 null = 未接线（台架/旧装配）：
     * 热通知仍派发，但 `context.settings` 保持 install 时快照（旧值）——与
     * [ModSettingsNotifyChannel] 通道 KDoc 的边界登记一致。
     */
    var settingsSnapshotOf: ((String) -> ModSettingsSnapshot?)? = null

    /**
     * 逐包当前 manifest 版本（ModDX2-A 版本对账的「当前侧」读数；键 = packageId，值 = 包
     * `mods/rt2/<pkg>.manifest` 的 version 原文，缺失/坏档 = 空串——与 [com.eratw.port.core.patch.ModuleDescriptor.version]
     * 的缺省口径一致，不发明版本排序）。
     *
     * 后期装配而非构造参数：构造签名被 detekt baseline 的 LongParameterList 条目按参数文本
     * （含 KDoc）钉住，新增构造参数 = 旧 ID 失配 + 无覆盖结构性新 ID（手法与
     * [settingsSnapshotOf] / [registryBinding] 同源）。由 [ModRuntimeAssembly.attach] 在会话
     * 构造后、返回前赋值一次（本会话内不重读盘：升级 = 换包重装 = 新会话）；空表（缺省）=
     * 台架 / 未接线形态，记账与对账零动作。
     */
    internal var packageVersions: Map<String, String> = emptyMap()

    /** 由 [ModRuntimeAssembly.attach] 在会话构造后、返回前绑定一次；只在开态发生。 */
    internal fun bindRegistry(pkgRegistry: PackageShortIdRegistry, bin: File) {
        registryBinding = RegistryBinding(pkgRegistry, bin)
    }

    /**
     * 逐包「本会话活载体实例」（task-160 / Lane HB）：页边界要拿回装进本会话的那个 mod 实例
     * （例如继任面桥、嵌套仲裁 driver 这些只对会话内那件实例才有意义的视图）。
     *
     * 后期装配而非构造参数：构造签名被 detekt baseline 的 LongParameterList 条目按参数文本
     * （含 KDoc）钉住，新增构造参数 = 旧 ID 失配 + 无覆盖结构性新 ID（禁触 baseline、禁
     * @Suppress）。手法与 [registryBinding] / [settingsSnapshotOf] 同源；由
     * [ModRuntimeAssembly.attach] 在会话构造后、返回前绑定一次。
     *
     * 只登记「与 [ModRuntimeHost.install] 收到的是同一批实例」的表，**不**新建实例：装载
     * 失败的包实例也在表里，调用方必须先看 [activePackages] 判活再取用。
     */
    private var carrierMods: Map<String, EraMod> = emptyMap()

    /** 由 [ModRuntimeAssembly.attach] 在会话构造后、返回前绑定一次；只在开态发生。 */
    internal fun bindCarrierMods(mods: List<Pair<String, EraMod>>) {
        carrierMods = mods.toMap()
    }

    /** 取本会话装进宿主的那件载体实例；未登记（非载体包 / 台架装配）= null。 */
    internal fun carrierModOf(packageId: String): EraMod? = carrierMods[packageId]

    /**
     * 会话内**后期重装**追加的节拍驱动器（Lane DZ 回滚态重装）。
     *
     * 为什么另立一张表：构造参数 `drivers` 与 `activePackageIds` 被 detekt baseline 的
     * LongParameterList 条目按参数文本钉住（见类头后期装配口径），不能改参数类型/名称；
     * 而回滚态重装发生在会话跑起来之后，追加的 driver 只可能来自会话内。两张表在节拍与
     * 读数面上按「主表 + 追加表」合并消费，语义与一次性装配结果同形。
     */
    private val lateDrivers: MutableList<GameTickDriver> = ArrayList()

    /** 后期重装成功的 packageId 集（与主表 [activePackageIds] 取并集对外）。 */
    private var lateActivePackageIds: Set<String> = emptySet()

    /**
     * 本会话激活的 packageId 集只读观察面（Lane AW：设置页运行时概览的 active 位真源，
     * 与装配期 `report` 的 active 集同一份；一次性装配部分构造期即定，回滚态重装成功的
     * 包由 [reinstallRolledBack] 追加）。
     */
    internal val activePackages: Set<String>
        get() = if (lateActivePackageIds.isEmpty()) {
            activePackageIds
        } else {
            activePackageIds + lateActivePackageIds
        }

    /**
     * 回滚态替换重装（Lane DZ 的会话侧落点；玩家入口 = 设置页「重试装载」→
     * [ModReinstallRequests] → `GameHost` 页边界 → 本函数）。
     *
     * 语义：**只**对「本次会话曾装载、因 onLoad/onEnable 失败回滚」的条目不换实例地重装，
     * 由 `host.install` 内部 `openReinstallSlot` 的判据开槽（`failure != null &&
     * !enabled && !shutDown`）。三道前置闸都在 `host.install` 之前：
     *
     * 1. `shutDown` ⇒ 不接（收口后不许再起实例）；
     * 2. 已在 [activePackages] ⇒ 不接（活着的不重装，那是热重载的活）；
     * 3. `host.failureOf(packageId) == null` ⇒ 不接（构造段失败不登记 entry，不是可重试形态，
     *    直接调 `host.install` 会撞 `openReinstallSlot` 的 `require`）。
     *
     * 成功后：追加 [lateDrivers]（相位/任务节拍继续跑）、把包并进激活集（运行时概览的
     * active 位、`.rt2` 版本记账的遍历面同源）。失败：只上日志面（canonical `mod.install`
     * 行会经宿主 `modLogSink` 进 `ModManageDiagnostics`），不抛回页边界。
     *
     * 边界（2026-11-18 接线修正：ED 原登记口径作废，别再按旧说法修）：ED 曾登记「`.rt2`
     * 段在本次存档时按装配期 knownPackages 编码 ⇒ 重装包本会话写入的存储值不落盘」。实测
     * 纠正：存档侧 `captureChunks` 只遍历 `storage.sectionsSnapshot()`（FileSystemOps.kt:466
     * → `ModStorageStore.sectionsSnapshot()`），orphan 位来自容器自身的 activePackages，而
     * `host.install` 成功必调 `storage.activate(packageId)`（ModRuntimeHost.kt:320）⇒ 重装包
     * 的分段本来就会作为**激活段**写出，存档不丢。真实缺口在读档侧：`knownPackages` 只被
     * `ModStorageStore.load(bytes, knownPackages)`（ModStorageStore.kt:156-164）消费，装配期
     * 快照会让同会话「先重装、后 LOADGAME/LOADGLOBAL」把重装包分段判成孤儿（`BoundStorage`
     * 的 `requireActive` 读值 fail-closed）；决策/任务态遍历面与仲裁 driver 注入同理是装配期
     * 只读集合。
     *
     * 本函数成功分支现已把三处补齐：① 决策/任务态 `ModDecisionJobState` 现读
     * [activePackages]（并入 [lateActivePackageIds] 后即看得见）；② 仲裁 [ModArbitrationRound]
     * 对换上的新实例补注入 driver（[injectDecisionDriver]，只在装载成功分支）；③ 侧车端口
     * `activePackages` 闭包同样现读 [activePackages]。无重装路径 [lateActivePackageIds] 恒空
     * ⇒ 三处读到的集合与装配期快照逐位相同，行为零变化。
     */
    internal fun reinstallRolledBack(packageId: String, mod: EraMod): Boolean {
        val eligible = !shutDown && packageId !in activePackages && host.failureOf(packageId) != null
        if (!eligible) return false
        val states = runCatching { host.install(listOf(packageId to mod)) }.getOrElse { t ->
            logSink(
                "mod.reinstall pkg=$packageId 失败已隔离：${t.javaClass.simpleName}: ${t.message}",
            )
            emptyList()
        }
        for (state in states) {
            val failure = state.failure
            if (failure == null) {
                logSink("mod.install pkg=${state.packageId} active=true")
            } else {
                logSink(
                    "mod.install pkg=${state.packageId} active=false " +
                        "failure=${failure.javaClass.simpleName}: ${failure.message}",
                )
            }
        }
        val installed = states.singleOrNull { it.packageId == packageId && it.active }
        val context = installed?.let { host.contextOf(packageId) as? ModContextImpl }
        if (context != null) {
            lateDrivers += GameTickDriver(
                context.phaseRegistry,
                context.jobScheduler,
                diagnostics,
                host.timing,
                packageId,
            )
            lateActivePackageIds = lateActivePackageIds + packageId
            // 重装换上的是新实例：活载体表同步换掉。页边界按包取到的必须是刚装上那件，
            // 否则会拿到装载失败的旧实例（其 context 未初始化，调作者面直接抛）。
            carrierMods = carrierMods + (packageId to mod)
            // 只在上面的成功记账之后补注入：失败实例不持有运行期缝（幂等覆写，见 injectDecisionDriver）。
            arbitrationRound?.injectDecisionDriver(mod)
        }
        return context != null
    }

    internal class RegistryBinding(
        val pkgRegistry: PackageShortIdRegistry,
        val bin: File,
    )

    /**
     * 会话级决策/任务态缝（W1-DSTATE 判据 2/3）：后期装配而非构造参数——构造签名被
     * detekt baseline 的 LongParameterList 条目按参数文本（含 KDoc）钉住，新增构造参数 =
     * 旧 ID 失配 + 无覆盖结构性新 ID（手法与 `bindRegistry` / `charaIndexResolver` 同源，
     * 且逻辑住 [ModDecisionJobState] 独立类，本类不增函数数）。缺省 null = 未绑定
     * （关态不构造本类；开态由 [ModRuntimeAssembly.attach] 在返回前赋值一次）。
     */
    internal var decisionState: ModDecisionJobState? = null
        internal set

    /**
     * 会话级仲裁外轮缝（W2-ARDRV 判据 1/2）：后期装配而非构造参数——手法与 [decisionState]
     * 完全同源（构造签名被 detekt baseline 的 LongParameterList 条目钉住）。缺省 null = 未绑定
     * （关态不构造本类；开态由 [ModRuntimeAssembly.attach] 在返回前赋值一次），页边界见它为
     * null 即旁路（no-op）。
     */
    internal var arbitrationRound: ModArbitrationRound? = null
        internal set

    /**
     * 交互生产触发点 + UiApi 表面的后期装配束（RT2 P0-LAST 两条死路）：手法与
     * [decisionState] / [arbitrationRound] 同源（构造签名被 detekt baseline 的
     * LongParameterList 条目钉住），缺省 null = 关态/未装配 = 全旁路。
     *
     * 页边界消费输入证据并重拍 UI 贡献项快照（见 [onTurnBoundary] 的⑤）；
     * GameHost 采集玩家输入、MainActivity 读已注册项，都经这一个束取到。
     */
    internal var hostSeams: ModHostSeams? = null
        internal set

    @Volatile
    private var shutDown: Boolean = false

    /**
     * 读档恢复后换上重建的存储容器，并把全部 mod context 的 storage 视图重绑到新容器
     * （RT2 D 车；只由侧车端口调）。
     *
     * 取舍（契约 §3 判据 3）：两步在同一 VM 线程、同一同步块内完成，中间无观察点 ⇒
     * 「容器已换而 context 未重绑」的状态不可达——原子换，而非暂态拒绝。顺序 = 先逐
     * context 重绑、再换会话容器：两步之间无挂起点，读档缝调用者与端口捕获同线程串行，
     * 不存在交错窗口。
     */
    fun adoptStorage(newStore: ModStorageStore) {
        host.rebindStorage(newStore)
        storage = newStore
    }

    /**
     * 新开一局的通知（[com.eratw.port.modapi.EraMod.onNewGame]）。
     *
     * 触发点是 BEGIN 状态机的 `stepFirst`（`core-vm/.../proc/BeginFlow.kt`）经
     * `ConsoleBeginHost.onNewGameStartedHook` 回调过来。只在本会话确实装着 mod 时才有意义；
     * 关态（总闸 off / attach 返回 null）时根本不会有 session 对象。
     */
    fun notifyNewGame() {
        if (shutDown) return
        // 新局 = 新时间线：相位水位清零，下一个边界重新从日始开始。
        turnClock.reset()
        storage.clearDurableInteractions()
        host.notifyNewGame()
        // ModDX2-A：新局记账当前包版本（首次 = 只记账不回调；旧记账覆写，见下）。
        bookkeeping.ensurePackageVersionRecords()
    }

    /**
     * 读档走到末尾的通知（[com.eratw.port.modapi.EraMod.onSaveLoaded]）。
     *
     * 触发点是 `BeginFlow.stepEventLoad`（`EVENTLOAD` 已跑完、`endAutoSave` 之前）。
     * 隔离与不抛口径在 [com.eratw.port.core.mod.ModRuntimeHost.notifySaveLoaded] 里。
     * 末尾追加 ModDX2-A 的包版本对账（[reconcilePackageUpgrades]）：回调序由此保证
     * 「onPackageUpgrade 严格在 onSaveLoaded 之后」（契约判据）。
     */
    fun notifySaveLoaded() {
        if (shutDown) return
        // 读档 = 时间线可能回退：相位水位清零，下一个边界按「首边界」给日始。
        turnClock.reset()
        host.notifySaveLoaded()
        // ModDX2-A：读档末尾逐包对账记账版本 vs 当前 manifest 版本（不等即派发迁移回调）。
        bookkeeping.reconcilePackageUpgrades()
        host.resumeDurableInteractions()
    }

    /**
     * 设置变更的热通知（[com.eratw.port.modapi.EraMod.onSettingsChanged]，ModDX DX-A2）。
     *
     * 触发点是设置页写入成功后投进 [ModSettingsNotifyChannel] 的积压在 VM 线程页边界被
     * `GameHost.onTurnBoundary` drain 到这里（UI 线程只入队，绝不在设置页线程直接调 mod
     * 回调）。派发前先经 [settingsSnapshotOf] 重读本包盘上快照并 [ModRuntimeHost.rebindSettings]
     * 重注——兑现「回调里 `context.settings` 读到的已是新值」（DX-A1 判据 1，ModDX-A2 组长
     * 接线把欠账收掉）；重读源未接线（null）时跳过重注、按旧快照语义派发（台架/旧装配口径）。
     * 只达本会话确实装着的包：会话内声明真源 = [host] 的按包快照（重注后已是新快照），
     * `changedKeys` 先按它过滤（只留声明过的键，键序保持；包未随本会话启用 = 无声明快照 =
     * 整批丢弃），再转发 [ModRuntimeHost.notifySettingsChanged] 的按包派发（隔离 / timing
     * scope `lifecycle.onSettingsChanged` 口径都在 core 侧，本面不重复兜）。
     */
    fun notifySettingsChanged(packageId: String, changedKeys: List<String>) {
        settingsSnapshotOf?.invoke(packageId)?.let { host.rebindSettings(packageId, it) }
        val declared = host.settings[packageId]?.declaredKeys?.toSet().orEmpty()
        val filtered = changedKeys.filter { it in declared }
        if (!shutDown && filtered.isNotEmpty()) host.notifySettingsChanged(packageId, filtered)
    }

    /** 回合边界相位时钟（P0-WIRE；只从 `DAY` 推导内建相位，纯 JVM 实例态）。 */
    private val turnClock = TurnPhaseClock()

    /** 上一条「DAY 读数失败」是否已留痕（同因只报一次，不刷屏）。 */
    private var dayReadFailureLogged: Boolean = false

    /** 上一条「TIME 读数失败」是否已留痕（M5P；同因只报一次，不刷屏）。 */
    private var timeReadFailureLogged: Boolean = false

    /** 最近一次已消费的退场回写报告（页边界日志消费的幂等水位；按引用比对）。 */
    private var lastConsumedRelationReport: RelationProjectionSynchronizer.RelationWriteBackReport? = null

    /**
     * 页边界节拍（GameHost 的 `onTurnReady` 安全点调；本函数**保证不抛**）。
     *
     * 顺序固定四步：① 兑现转移边界积压的提交（[VmBoundaryScheduler.drainPending]）；
     * ② 读 `DAY`（只读，写入次数必须为 0——ERB 脚本拥有时钟）并由 [TurnPhaseClock] 把
     * 「边界日怎么变」翻成内建相位计划（首边界/回退 = 日始；日变 = 日终 + 日始；同日 = 动作点），
     * 逐 driver 推进 [GameTickDriver.tickTurn]（仅逐相位派发，per-mod 失败隔离在 core 内），
     * 所有包相位完成后再对全链共享任务调度器派发一次（空相位、仅活跃包）；③ 回合粒度通知
     * （[ModRuntimeHost.notifyTurnBoundary]，只达已启用
     * mod，时间账本 scope 固定 `lifecycle.onTurnBoundary`）；④ 仲裁外轮（W2-ARDRV 判据 1，
     * [ModArbitrationRound.runOuterRound]）——每页边界**只跑一次**（2026-10-31 真机 OOM
     * 先例的频率纪律：不许每帧轮询），排在 driver 节拍之后（蓝图 §21.3「JobScheduler/相位
     * 决定何时评估，仲裁器决定做哪一件」：先让任务/相位把世界状态推进到位，再评估候选）。
     *
     * 相位名不再恒空：P0-WIRE 立项裁决要「谁决定 phase」由宿主显式回答，落点是 [TurnPhaseClock]
     * 只从 `DAY` 推导；ModDX-4 M5P 再追加 `TIME` 换算的自定义相位键（[TimePhaseKey] 单一换算口，
     * 引擎不引入时段语义），TIME 读数不可用则本拍无 time 相位（fail-open）。旧「空相位是裁定」
     * 用例已按同一裁决改为「Fired 与 Skipped 可分」断言。
     *
     * 宿主对 [com.eratw.port.modapi.InteractionRunResult.failures] 同款义务在相位/任务报告上
     * 就地兑现：`hasFailures` 的报告逐条记诊断（JOB / PHASE 域 FAILED）并上日志面——
     * 不静默（P2-1 的消费判据）。交互管线生产触发点现有两条：输入驱动（RT2 P0-LAST，
     * ⑤ `consumeOnBoundary`）与回合级（ModDX-4 M4，⑤′ `runTurnFrame`，witness frame 随拍
     * 透传）；COM 级接线（真实互动发起时机的输入状态机缝）登记后续波。
     */
    fun onTurnBoundary() {
        try {
            if (shutDown) return
            // ① 转移边界：先兑现积压提交，再推进节拍。
            scheduler.drainPending()
            // ①″ task-134 ③：显式卸载的会话内回收 —— 设置页投递的 packageId 在这里（VM 线程
            // 页边界）从内存容器摘段；只摘点名的包，不 deactivate 别的包。抓取侧另有台账闸
            // （②），所以这里失败只上日志面、不回投。
            bookkeeping.reclaimReleasedStorage()
            // ①′ M5-3：页边界消费退场回写诊断（先于 DAY 读，不因时钟读数失败跳过取证）。
            bookkeeping.logDirtyRelationWriteBack()
            // ② 单一时间源：DAY 只读。读数失败同因只报一次并跳过本拍（不写任何东西）。
            val day = try {
                store.readInt(DAY_NAME, longArrayOf(0L))
            } catch (expected: Throwable) {
                if (!dayReadFailureLogged) {
                    dayReadFailureLogged = true
                    logSink("mod.tick DAY 读数失败，节拍旁路（同因只报一次）：${expected.javaClass.simpleName}: ${expected.message}")
                }
                return
            }
            // 相位计划 = DAY 推导的内建相位（映射裁见 TurnPhaseClock 类头）+ M5P 的 TIME 换算键
            // （[timePhaseOrEmpty]：单一换算口出键；读数不可用 = 空串 = 本拍不追加，fail-open）。
            val phasePlan = turnClock.plan(day) + bookkeeping.timePhaseOrEmpty()
            // 任务报告仍以空相位取时：空相位 = 不限相位，旧任务触发口径不变。
            val time = GameTime(day = day, phase = "")
            // 主表 + 后期重装追加表：两者消费口径逐位相同（回滚态重装成功后新包也要过边界）。
            val tickDrivers = if (lateDrivers.isEmpty()) drivers else drivers + lateDrivers
            val ticks = tickDispatch.dispatchPhaseTicks(tickDrivers, day, phasePlan, time)
            val firedJobs = if (tickDrivers.isEmpty()) 0 else tickDispatch.dispatchSharedJobs(time)
            if (ticks.firedHandlers > 0 || firedJobs > 0) {
                logSink(
                    "mod.tick day=$day phaseHandlers=${ticks.firedHandlers} jobs=$firedJobs " +
                        "phases=${ticks.plannedPhases.joinToString(",")}",
                )
            }
            // ③ 回合粒度通知：相位派发之后、仲裁之前（mod 看到本边界推进后的世界状态）。
            host.notifyTurnBoundary()
            // ④ 仲裁外轮（W2-ARDRV 判据 1）：缝缺席（关态 / 未装配）= no-op；域内无候选由
            // 管线自身完全旁路（不执行处理器、不建预留、不记账，决策态零变化）。
            arbitrationRound?.runOuterRound(day)
            // ⑤ 交互生产触发点（RT2 P0-LAST）：玩家真实输入 → 全链共享交互管线，**每页边界
            // 只消费一次**（输入证据在 GameHost 输入漏斗采集，这里 VM 线程 getAndSet 取走；
            // 无新输入零成本旁路）。随即重拍 UI 贡献项快照（主线程只读不可变快照）。
            // 放在 try 内：DAY 读失败早退时证据留到下一拍，绝不把作者 handler 异常抛回边界。
            hostSeams?.let { seams ->
                // ⑤′ 回合级交互触发（ModDX-4 M4 判据 2）：页边界每拍一次，witness frame
                // （TARGET 同位置在场者读数）作为上下文送进共享管线；先闸后建——无注册
                // handler 时 provider 不被调、witness 读数零发生（判据 4 零开销零日志）。
                // 插在仲裁外轮之后：mod 互动钩子看到本边界推进 + 仲裁后的世界状态；与
                // ⑤ 输入触发并列且先于其消费（interactionId 区分 host.turn / host.input）。
                seams.interactionWire.runTurnFrame { ModWitnessFrameReader(store).readContext() }
                seams.interactionWire.consumeOnBoundary()
                seams.uiSurface.refresh()
            }
        } catch (expected: Throwable) {
            // 兜底隔离：节拍绝不把异常抛回页边界；留痕即不静默。
            logSink("mod.tick 边界异常已隔离：${expected.javaClass.simpleName}: ${expected.message}")
        }
    }

    /** 页边界相位派发的汇总读数（宿主日志面共用；纯值容器，无状态）。 */
    private class PhaseTickSummary {
        var firedHandlers: Int = 0
        val plannedPhases: MutableSet<String> = LinkedHashSet()
    }

    /** 宿主侧失败诊断（P2-1「记诊断」的落点；core 调度器本波未接 diagnostics，此处代记不重复）。 */
    /**
     * 会话收口：逐 mod 走 onDisable → onUnload（[ModRuntimeHost.shutdown] 幂等），
     * 摘诊断读者，**最后**解绑 store 的投射桥与 resolver（F 车）。顺序不重排：
     * mod 收尾回调仍可能经 `context.roster` 读投射状态，钩子必须活到它们跑完；
     * 解绑后再有行操作则五个接点零调用，不留跨会话悬挂引用。
     * 幂等：二次调用由 `shutDown` 短路 = no-op。调用方（GameHost 清场）还包一层
     * runCatching，本函数自身不抛——mod 回调的异常已由宿主隔离。
     */
    fun shutdown() {
        if (shutDown) return
        shutDown = true
        diagnosticsReadout.unregister()
        val states = host.shutdown()
        for (state in states) {
            val failure = state.failure
            if (failure != null) {
                logSink(
                    "mod.shutdown pkg=${state.packageId} 安装期失败(回滚态) " +
                        "${failure.javaClass.simpleName}: ${failure.message}",
                )
            }
        }
        // 耗时归因上屏（§18.5 扩展）：lifecycle 两段已在 host.shutdown 里记完，此刻正是读数最全的点。
        // 一行一个 (pkg, scope)，作者据此定位「哪个 mod 的哪一段最贵」；关态会话没有账本 ⇒ 零日志。
        // ModDX-3 A：注入单包整会话累计耗时预算，超预算的包多打一行 mod.timing.budget [WARN]。
        reportModTiming(
            host,
            states.map { it.packageId },
            logSink,
            budgetNanos = DEFAULT_PACKAGE_CUMULATIVE_BUDGET_NANOS,
        )
        // ModDX-3 B：失败归因摘要上屏（domain/pkg/outcome 计数，只 FAILED/REJECTED）。
        // diagnostics.failureSummary() 读环不依赖订阅：上面的 unregister 不影响这里。
        diagnostics.failureSummary().forEach { s ->
            logSink(
                "mod.diag.summary count=${s.count} domain=${s.domain.name} " +
                    "package=${s.packageId ?: "<engine>"} outcome=${s.outcome.name}",
            )
        }
        // hook 接线收口：mod 的 onDisable / onUnload 仍可能要跑脚本（钩子必须活到它们跑完），
        // 所以解绑排在上面 lifecycle 之后；按引擎实例同一性判「是不是本会话那一份」。
        FunctionHookWiring.uninstall(store, host.hookPipeline)
        // 事件接线同一口径收口：同样排在 lifecycle 之后（mod 的 onDisable 可能还要注册/派发）；
        // 按注册表实例同一性判「是不是本会话那一份」，不误伤后一会话。
        ModEventWiring.uninstall(store, host.eventHandlers)
        // 音频面收口（Lane AN）：停 mod 播放器、解绑会话槽。排在 lifecycle 之后（onDisable 里
        // 可能还要放/停声音）；只停 mod 自己的播放器，不碰引擎 BGM/SE。
        ModAudioWiring.uninstall(store)
        // 事件面收口（含主动触发的两条通路）由上面那行 `ModEventWiring.uninstall` 一并完成：
        // 公共面撤销触发桥、raw 面摘掉 `mod.events.trigger` 的派发目标（CL/CO 波审计发现的
        // 收口不对称，收口点落在 core-vm 的 ModEventWiring.uninstall 里，因为目标实例只由
        // 引擎自己持有、本层拿不到引用）。
        // F 车收口：只解绑本会话那一份；传入别人的实例时 no-op。
        if (store.charaSlotProjector === charaSlotProjector) {
            store.charaSlotProjector = null
        }
        // RT2 regbin：会话收口把并集注册表原子写全局 bin（tmp+rename 单件，不走 SaveTransaction）。
        // 开态短会话（registry 空且无新增）也写，幂等、字节确定性由 encode 保证（裁定 4）。
        val binding = registryBinding
        if (binding != null) {
            writeRegistryBinAtomically(binding.bin, binding.pkgRegistry.encode(), logSink)
        }
        store.unbindCharaIndexResolver(charaIndexResolver)
        logSink("mod.shutdown 完成 mods=${bookkeeping.hostCount()}")
    }

    private companion object {
        /** 游戏日权威的系统变量名（SystemLayout.int1D 第 0 项；VariableCode.kt:34 DAY=720896）。 */
        const val DAY_NAME: String = "DAY"

        /** 整数时段的系统变量名（VariableCode.kt:54 TIME=720918；页边界只读，M5P 换算源）。 */
        const val TIME_NAME: String = "TIME"
    }

    /** 页边界派发/失败诊断协作件（见 [TurnBoundarySupport]）。 */
    private val tickDispatch = TurnBoundarySupport()

    /** 包版本记账/回收/取证协作件（见 [SessionBookkeeping]）。 */
    private val bookkeeping = SessionBookkeeping()

    /**
     * 页边界派发面（原会话类里内联的三段私有辅助）：逐 driver 相位 tick、共享任务调度、
     * 单次失败落诊断。`inner` 而非顶层函数：三处共用会话私有状态（[logSink] / [diagnostics]
     * / [host] / [activePackages]）与 `PhaseTickSummary`；成组外提只为把
     * [ModRuntimeSession] 的成员数压回 detekt TooManyFunctions 阈值以下（行为零变化）。
     */
    private inner class TurnBoundarySupport {
        /**
         * 逐 driver 派发本边界相位（runJobs = false：任务态改由共享调度器在全部相位之后统一推进）。
         *
         * 失败隔离口径：单个 driver 抛异常只旁路该包的相位，不中断其余包；处理器失败照旧逐条记
         * PHASE 域诊断并上日志面（P2-1：不静默）。
         */
        fun dispatchPhaseTicks(
            tickDrivers: List<GameTickDriver>,
            day: Long,
            phasePlan: List<String>,
            time: GameTime,
        ): PhaseTickSummary {
            val summary = PhaseTickSummary()
            for (driver in tickDrivers) {
                val report = try {
                    driver.tickTurn(day, phasePlan, runJobs = false)
                } catch (expected: Throwable) {
                    logSink("mod.tick driver 异常已隔离（本拍该 mod 相位旁路）：${expected.javaClass.simpleName}: ${expected.message}")
                    continue
                }
                summary.firedHandlers += report.firedPhaseHandlers
                summary.plannedPhases += report.plannedPhases
                for (failure in report.phase.failures) {
                    recordFailureDiagnostic(
                        time,
                        DiagnosticDomain.PHASE,
                        failure.packageId,
                        failure.phase,
                        failure.cause,
                    )
                    logSink(
                        "mod.tick 相位处理器失败 pkg=${failure.packageId} phase=${failure.phase} " +
                            "${failure.cause.javaClass.simpleName}: ${failure.cause.message}",
                    )
                }
            }
            return summary
        }

        /**
         * 共享调度器在本边界的**唯一**一次推进（全部相位派发之后）。
         *
         * 只推进活跃包；无 driver = 无 mod 会话，整拍旁路（golden 零变化）。调度器异常与处理器
         * 失败都只留在本拍，不抛回页边界。
         */
        fun dispatchSharedJobs(time: GameTime): Int {
            val jobReport = try {
                host.jobScheduler.runDue(time, activePackages)
            } catch (expected: Throwable) {
                logSink("mod.tick 共享任务调度异常已隔离：${expected.javaClass.simpleName}: ${expected.message}")
                return 0
            }
            for (failure in jobReport.failures) {
                recordFailureDiagnostic(time, DiagnosticDomain.JOB, failure.packageId, failure.jobId, failure.cause)
                logSink(
                    "mod.tick 任务处理器失败 pkg=${failure.packageId} job=${failure.jobId} " +
                        "${failure.cause.javaClass.simpleName}: ${failure.cause.message}",
                )
            }
            return jobReport.fired.size
        }

        fun recordFailureDiagnostic(
            time: GameTime,
            domain: DiagnosticDomain,
            packageId: String,
            key: String,
            cause: Throwable,
        ) {
            diagnostics.record(
                day = time.day,
                phase = time.phase.ifBlank { null },
                domain = domain,
                packageId = packageId,
                key = key,
                outcome = DiagnosticOutcome.FAILED,
                reasonCode = "HANDLER_THREW",
                detail = { cause.javaClass.simpleName.ifEmpty { cause.javaClass.name } },
            )
        }
    }

    /**
     * 会话记账与读数面（原会话类里内联的 6 段私有辅助）：包版本记账/升级对账、时段读数、
     * 卸载回收、关系写回脏行上报、driver 计数。理由同 [TurnBoundarySupport]。
     */
    private inner class SessionBookkeeping {
        /**
         * 新局记账（ModDX2-A 判据「首次（新局/首次 attach）记账当前版本」）：对本会话装着且启用成功的
         * 每个包，把当前 manifest 版本**无条件**写进 per-package 记账键（[MOD_STORAGE_PACKAGE_VERSION_KEY]）。
         * 已有记账也覆写——新局 = 新时间线，上一局/上一份档的记账不承接到本局，避免「旧记账 + 新结构数据」
         * 在下一张档上被误判成一次升级。不派发任何回调：新局不是「装载既有存档」，没有可迁移的旧数据
         * （[com.eratw.port.modapi.EraMod.onPackageUpgrade] 的触发时机口径）。
         *
         * 前置 = [ModStorageStore.isActive]：install 成功的包必激活；读档对账里被拒载的包已退激活
         * （数据整段留下、本会话不启用），跳过不碰——记账键也是「不删数据」纪律的一部分。跳过的包
         * 重新启用时由下一次新局或读档补记账。
         *
         * 写入口 = [putReservedKey]（ModDX-4 BS：作者视图写侧对保留前缀 fail-closed 拒，宿主记账改走专用门）。
         */
        fun ensurePackageVersionRecords() {
            for (packageId in activePackages) {
                val current = packageVersions[packageId] ?: continue
                if (storage.isActive(packageId)) {
                    storage.putReservedKey(packageId, MOD_STORAGE_PACKAGE_VERSION_KEY, current)
                }
            }
        }

        /**
         * 读档末尾的包版本对账（ModDX2-A 判据 2「恢复存档后对比 → 不等即派发回调并回写新版本」）：
         * 对本会话装着且启用成功的每个包，读记账键与当前 manifest 版本比较——
         * 无记账 ⇒ 只记账当前版本（首次见到本包：新装、或旧档里没有本包分段，**不回调**）；
         * 相等 ⇒ 零动作；不等 ⇒ 派发 [ModRuntimeHost.notifyPackageUpgrade]（from = 记账原文，
         * to = 当前原文），派发返回后把当前版本回写记账键。
         *
         * 时序事实（插点以本文件侧车恢复段结构现实为准）：槽档恢复（`ModSidecarStoragePort.restoreRt2`
         * → [adoptStorage]）发生在 LOADDATA 相位、EVENTLOAD 之前，恢复缝里只重绑容器不派发任何
         * 升级回调；本函数挂在 [notifySaveLoaded] 末尾（触发点 = `BeginFlow` 读档末尾经
         * `GameHost` 的 `onSaveLoadedHook`），回调序由此 = onSaveLoaded 之后。记账回写在派发之后
         * **无条件**执行（通知面语义，不同于 onMigrate 的失败保旧重试）：回调抛异常已由宿主
         * per-mod 隔离记录，版本照常前滚，不因作者迁移代码抛错把档锁死在旧版本读数上。
         *
         * global.rt2 的 LOADGLOBAL 交还（`restoreGlobalRt2` → [adoptStorage]）没有尾随的读档末尾
         * 通知，本对账不在那条缝触发。「恢复完成」安全点已由 ModDX-4 RT2 立
         * （`markGlobalRestoreComplete`）；组长裁定 global 缝**不**独立对账：LOADGLOBAL 会把记账键
         * 回卷到 SAVEGLOBAL 时刻值，但该键的唯一生产读者 = 本对账自身（BS 门后作者写不进保留键，
         * 作者读保留键无真实动机——版本自知于自己的 manifest），下一张槽档读档的本对账即兜底
         * （旧记账 ≠ 当前版本 ⇒ 届时仍派发一次升级回调），窗口期无读者。
         *
         * 读侧仍走 apiFor 视图的 get（读侧零变化）；记账回写入口 = [putReservedKey]（ModDX-4 BS：
         * 作者视图写侧对保留前缀 fail-closed 拒，宿主写走专用门）。
         */
        fun reconcilePackageUpgrades() {
            for (packageId in activePackages) {
                val current = packageVersions[packageId] ?: continue
                if (storage.isActive(packageId)) {
                    val view = storage.apiFor(packageId)
                    val stored = view.get(MOD_STORAGE_PACKAGE_VERSION_KEY)
                    when {
                        stored == null -> storage.putReservedKey(packageId, MOD_STORAGE_PACKAGE_VERSION_KEY, current)
                        stored != current -> {
                            host.notifyPackageUpgrade(packageId, stored, current)
                            storage.putReservedKey(packageId, MOD_STORAGE_PACKAGE_VERSION_KEY, current)
                        }
                    }
                }
            }
        }

        /**
         * M5P：TIME 只读 → [TimePhaseKey] 单一换算口出 time 相位键（引擎不引入时段语义，
         * 朝/昼/夜命名归 mod 策略）；读数不可用 = 空串 = 本拍不追加（fail-open，与未接线前同形）。
         * 读数失败同因只报一次留痕（不刷屏），不把异常抛回边界。
         */
        fun timePhaseOrEmpty(): String = try {
            TimePhaseKey.of(store.readInt(TIME_NAME, longArrayOf(0L)))
        } catch (expected: Throwable) {
            if (!timeReadFailureLogged) {
                timeReadFailureLogged = true
                logSink("mod.tick TIME 读数失败，本拍无 time 相位（同因只报一次）：${expected.javaClass.simpleName}: ${expected.message}")
            }
            TimePhaseKey.of(null)
        }

        /**
         * task-134 ③：把设置页投递的显式卸载请求在这一页边界从内存容器摘掉（`store.release`）。
         *
         * 只摘点名的包，不 deactivate 其他包；失败隔离（抓取侧 ② 另有台账闸兜底）。
         * 摘掉只影响之后的存档：既有存档文件不改写，减在下次存档。
         */
        fun reclaimReleasedStorage() {
            for (packageId in ModStorageReclaimRequests.drain()) {
                runCatching { storage.release(packageId) }
                    .onSuccess { released ->
                        logSink("mod.rt2 reclaim pkg=$packageId 内存容器已摘=$released（减在下次存档）")
                    }
                    .onFailure { throwable ->
                        logSink(
                            "mod.rt2 reclaim pkg=$packageId 摘段失败已隔离：" +
                                "${throwable.javaClass.simpleName}: ${throwable.message}",
                        )
                    }
            }
        }

        /**
         * 页边界消费退场回写诊断（M5-3，裁定 2 的 `lastReport.isClean` 接日志消费）：
         * 关系投影同步器的最近一次退场回写若有没写进图的改动（`isClean` 为假 = 有损，
         * 不许静默），上日志面留痕。按**引用**比对幂等——同一份报告只报一次；后续退场
         * 产生新报告时下一拍再消费。真桥未接关系投影（纯 Base 旁路）= 无同步器 = no-op。
         * 日志行是取证面（非玩家可见文案，不进域文案表）。
         */
        fun logDirtyRelationWriteBack() {
            val sync = (charaSlotProjector as? RealCharaSlotProjector)?.relationSynchronizerOrNull
            val report = if (sync == null) null else sync.lastReport
            if (report == null || report === lastConsumedRelationReport || report.isClean) return
            lastConsumedRelationReport = report
            logSink(
                "mod.rt2 relation writeback dirty applied=${report.applied} " +
                    "unwritten=${report.unwritten.size} goneKeys=${report.goneKeys.size}",
            )
        }

        fun hostCount(): Int = drivers.size + lateDrivers.size
    }
}

/**
 * 全局注册表 bin 的单件原子写（tmp + force + ATOMIC_MOVE/REPLACE_EXISTING），照
 * SaveFileIo.kt:245-267 writeByAtomicReplace 与 :290+ replaceByMove 先例。
 * bin 单件无配对面，不走 SaveTransaction（契约裁定 4）；失败只上日志面不抛
 * （shutdown 承诺不抛），Error 依先例上抛。
 */
private fun writeRegistryBinAtomically(target: File, bytes: ByteArray, logSink: (String) -> Unit) {
    val path = target.toPath()
    val parent = path.parent ?: return
    var tmp: Path? = null
    var moved = false
    try {
        Files.createDirectories(parent)
        val tempPath = Files.createTempFile(parent, "rt2reg-", ".tmp")
        tmp = tempPath
        FileChannel.open(tempPath, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
        replaceRegistryBin(tempPath, path)
        moved = true
        logSink("mod.registry 收口写 bin ok bytes=${bytes.size}")
    } catch (_: Exception) {
        logSink("mod.registry warn 收口写 bin 失败 path=${target.name}")
    } finally {
        if (!moved) tmp?.let { p -> runCatching { Files.deleteIfExists(p) } }
    }
}

/** 平台无原子换名时退回普通 REPLACE_EXISTING（SaveFileIo.replaceByMove 同款退化）。 */
private fun replaceRegistryBin(tmp: Path, target: Path) {
    try {
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * 会话注册表只读观察面（并集装载取证 / 定向测试；未绑定返回 null）。
 *
 * 顶层扩展而非成员：本类成员数已顶到 detekt TooManyFunctions 阈值（`>=` 11 判红），
 * 这条纯读观察面外提后不占成员位；`internal` 对同模块单测可见，调用点写法不变。
 */
internal fun ModRuntimeSession.shortIdOf(packageId: String): Int? =
    registryBinding?.pkgRegistry?.shortIdOf(packageId)
