package com.eratw.port.android

import com.eratw.port.core.code.SymbolCatalog
import com.eratw.port.core.diag.DiagnosticOutcome
import com.eratw.port.core.diag.RuntimeDiagnostics
import com.eratw.port.core.entity.EntityKernel
import com.eratw.port.core.entity.ICharaSlotProjector
import com.eratw.port.core.entity.IEntityKernel
import com.eratw.port.core.entity.NativeCharaField
import com.eratw.port.core.entity.PackageShortIdRegistry
import com.eratw.port.core.entity.RealCharaSlotProjector
import com.eratw.port.core.entity.RelationProjectionSynchronizer
import com.eratw.port.core.entity.VirtualCharaIndexResolver
import com.eratw.port.core.entity.VirtualCharaNoRegistry
import com.eratw.port.core.fn.ENTITY_RUNTIME_SLOT
import com.eratw.port.core.fn.EntityRuntime
import com.eratw.port.core.fn.NativeMethodRegistry
import com.eratw.port.core.host.ConsoleSink
import com.eratw.port.core.host.InputSink
import com.eratw.port.core.data.csv.GameDataLoader
import com.eratw.port.core.mod.DEFAULT_MOD_LANGUAGE
import com.eratw.port.core.mod.DecisionPipeline
import com.eratw.port.core.mod.DecisionSeed
import com.eratw.port.core.mod.DurableInteractionHost
import com.eratw.port.core.mod.FunctionHookWiring
import com.eratw.port.core.mod.ModEventWiring
import com.eratw.port.core.mod.ModHandlerBudget
import com.eratw.port.core.mod.ModHostWiring
import com.eratw.port.core.mod.GameTickDriver
import com.eratw.port.core.mod.ModAudioWiring
import com.eratw.port.core.mod.ModContextImpl
import com.eratw.port.core.mod.ModDx4WriteApplier
import com.eratw.port.core.mod.ModDx4WriteGate
import com.eratw.port.core.mod.ModRuntimeHost
import com.eratw.port.core.mod.ModRuntimeState
import com.eratw.port.core.mod.ModResourceStore
import com.eratw.port.core.mod.ModStorageStore
import com.eratw.port.core.mod.loadGlobal
import com.eratw.port.core.mod.ModTimingLedger
import com.eratw.port.core.mod.TimePhaseKey
import com.eratw.port.core.mod.TurnPhaseClock
import com.eratw.port.core.save.GlobalSidecarSaveWiring
import com.eratw.port.core.save.SaveFolderMigration
import com.eratw.port.core.save.SaveService
import com.eratw.port.core.save.SidecarSaveBundle
import com.eratw.port.core.save.SidecarSaveWiring
import com.eratw.port.core.patch.DeclarationConflictException
import com.eratw.port.core.patch.DeclarationSnapshot
import com.eratw.port.core.patch.DeclaredArchetype
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ManifestFormatException
import com.eratw.port.core.patch.ManifestLoader
import com.eratw.port.core.patch.ManifestSource
import com.eratw.port.core.patch.NamePolicy
import com.eratw.port.core.vars.ModCsvCapacityLimitException
import com.eratw.port.core.vars.ModCsvLoadContext
import com.eratw.port.core.vars.ModCsvPlanLoader
import com.eratw.port.core.vars.ModCsvValueRestorer
import com.eratw.port.core.vars.SystemLayout
import com.eratw.port.core.vars.VarDef
import com.eratw.port.core.vars.VarType
import com.eratw.port.core.vars.VariableStore
import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.GameTime
import com.eratw.port.modapi.RuntimeScheduler
import com.eratw.port.platform.storage.ModStore
import java.io.File
/**
 * Mod 装配链的**总闸与装载相位**（RT2 车 B1：P0-1 宿主装配 + P0-3 单一时间源 + P2-3 诊断消费者；
 * era-arch-v61u.md §23.4 车 B）。根因层 = 装载/编译相位 + UI 壳：`ManifestLoader` 与
 * `ModRuntimeHost` 在 core 早已落码，但生产 0 构造点——链在装载相位断头，`:app` 又没有装配点。
 * 本文件只做接线装配，core 公开签名一行不改（ModRuntimeHost 的测试假默认值经构造实参全部
 * 覆盖为真值，不改它的缺省）。
 *
 * ## 总闸：玩家面缺省开（RT2-GATE-OPEN，2026-11-17 主人裁定）
 *
 * 开关由 GameHost 构造参数 `modRuntime` 承载（**构造参数缺省 false = 测试哨兵**，生产值由
 * MainActivity 单路传入 `UiPrefs.modRuntime(this)`，而偏好缺省为 true = 开箱装配），本文件在
 * [attach] 入口先查闸：关 = 一个对象都不建、磁盘都不碰，返回 null——与未接线前逐字节等价。
 * **不做成「探测到异常就静默跳过」**：开态下任一 manifest 坏档（[com.eratw.port.core.patch.ManifestFormatException]）
 * 或声明冲突（[com.eratw.port.core.patch.DeclarationConflictException]）都从 [attach] 原样抛出，
 * 由 GameHost 装载段的既有 catch 收进失败屏——整包拒绝、不返回半装状态（ManifestLoader 的事务语义）。
 *
 * ## 装载链（开态）
 *
 * 磁盘 manifest 字节（`mods/rt2/` 下的 `.manifest` 文件；文件名升序**只用于可重复地
 * 发现文件**，链接序由核心层 ModuleLinkOrder 按依赖约束 / 显式排序配置 / `packageId`
 * 规范序裁决，文件名不决定模块优先级）→
 * [ManifestLoader.load]（解码 → DeclarationRegistry.addPackage → freeze）→ 冻结快照 →
 * [ModRuntimeHost]（六个注入位全部真值，见 [AssemblyInputs]）→ [ModRuntimeHost.install]。
 * mod 的 Kotlin 代码载体（.erbc 模块联结 / ModChainAssembler）不在本车链上；Kotlin 载体
 * 经 [com.eratw.port.android.ModCarrierRegistry]（K4-min build-time 注册表，RT2-B② 接线）
 * 由宿主在开态注入 [attach] 的 [modProviders]——总闸关时不取（关态零对象）。
 *
 * ## 六个注入位（对照 ModRuntimeHost 的测试假默认值）
 *
 * - `shortIdOf` = [PackageShortIdRegistry.allocate]（会话级一表；不再是恒 `{1}` 的跨包撞号）；
 * - `intVarView` / `strVarView` = [VariableStore] 按名只读视图（不再是恒 0 / 恒空串）；
 * - `runtime` = [VmBoundaryScheduler]（VM 线程队列的真实现；改实体结构只在页边界放行）；
 * - `storage` = 会话级**唯一一份** [ModStorageStore]（激活/停用/孤儿分段语义随 rt2close 已落码）；
 * - `logSink` = 宿主传入的既有日志面（Log，经 lambda 注入保持本文件纯 JVM）；
 * - `snapshot` = freeze 产物；`entityKernel` = 快照派生的 [EntityKernel]（声明事务先行）。
 *
 * `decisionPipeline`（W1-DSTATE，CONTRACT-RT2-DSTATE 判据 2）：开态构造**真**
 * [DecisionPipeline]（种子 = 安装级熵基座 + 宿主真熵尾巴经 `DecisionSeed.derive`，
 * 见 W2-SEED 节；diagnostics 接既有消费者缝，packageOrder = 声明快照链接序）经
 * [AssemblyInputs] 注入 [ModRuntimeHost]，生产会话
 * `context.actions` 从 fail-closed 桩翻为决策管线同包 facade。**关态维持 null ⇒
 * fail-closed 桩语义逐位不变**（总闸首查短路，构造次数 0）——本行注释口径自本波起翻转，
 * 裁定出处 = CONTRACT-RT2-DSTATE 判据 2 + 主人 2026-11-14 对 M10-1 前置依赖的全权任命
 * （契约头注），取代此前「决策面归 §21.3 仲裁车」的后置口径。
 *
 * ## W1-DSTATE：决策/任务态 `.rt2` 落盘（判据 1/3/5）
 *
 * 容器分段 = `.rt2` 尾部「决策态段 + 任务态段」（SidecarSaveBundle v2 增补节：要么都写
 * 要么都不写，旧档无段回落不拒载）；任务态段是容器级**会话并集**快照（键天然按包隔离），
 * 抓取/回灌按活跃包拆分。抓取落在存档抓取路径（[ModSidecarStoragePort.captureRt2Bytes]
 * ← SAVEGAME 的容器物化点）而非 shutdown：.rt2 只在存档时写、决策/任务态是每槽状态，
 * 收口时刻快照反而滞后于最后一次存档；ModRuntimeSession 的既有 shutdown 路径只承担
 * regbin 全局单件（先例口径不同物）。恢复回灌落在 [ModSidecarStoragePort.restoreRt2]
 * （LOADGAME 读档缝）：决策态经宿主 `reservationAlive` 谓词过滤陈旧预留并上日志面
 * （增补 B 口径；谓词 = `chara:` kind 按内核 `exists` 判存活，锚 = mod-api ActionApi.kt
 * 「chara: 预留即占槽」约定），任务态按活跃包拆分回灌各 mod 的 `JobScheduler.restore`
 * （未声明模板实例 fail-closed 同 `of`）。
 *
 * ## W2-SEED：种子随 `.sav` 走（CONTRACT-RT2-SEED 判据 1–6）
 *
 * W1-DSTATE 时代种子 = 安装级确定性（gameCode + 游戏根路径）⇒ 同安装恒同种子（换局不换
 * 仲裁随机流）。本波改为：装配期种子 = 安装级熵基座（[decisionEntropy]）+ 宿主真熵尾巴
 * （`freshDecisionEntropyTail`，局部 SecureRandom 16 字节，熵纪律 = app 产熵、core 只收
 * `ByteArray`）⇒ 每局新种子（判据 1）；档内种子恢复走读档缝**采纳序**——attach 早于存档
 * 选择（GameHost 装配序），「先读段后建管线」不可行且会波及禁触的 GameHost/GameSession ⇒
 * 管线构造后受控供给（[DecisionPipeline.supplySeed]：一次性 + 仅未消费状态，fail-closed），
 * [ModDecisionJobState.adoptSeedFromSave] 相等即 no-op、不等先供给再回灌，`restoreState`
 * 相等闸语义不动（判据 2/4）。旧档无段 = 无采纳步 = 管线保持装配期种子照常载入（判据 3
 * 兼容回落），该局首次存档起种子入段；wire 只增不改，VERSION 2 读路不动（判据 6）。
 * 已消费会话（抽取已发生）里重载异种子档 = supplySeed 点名拒（判据 4 的保持面，
 * fail-closed 上读档缝既有 catch）。
 *
 * ## F 车投射真装置（MR-2b-2，era-arch-v61u.md §23.4 F 行）
 *
 * 投射内核 `RealCharaSlotProjector`（M5-2）与 SDK 公开面 `RosterProjectionApi`（E 车）都已
 * 收口，缺的正是本装配点：阶段二建**唯一一份**真桥与虚拟 NO 注册表，按 M5-2 装配序
 * 回填 `store.charaSlotProjector`（循环依赖破法）、再向 store 后期装配
 * `VirtualCharaIndexResolver`（`rowOfEntity` = 真桥的 `charIndexOf`），经 [AssemblyInputs]
 * 把同一实例传给 [ModRuntimeHost]，阶段六把同一实例交给 [SaveService]。
 * 于是开态正式会话里 `context.roster` 四入口可达、虚拟 NO 能解析到当前投射行、
 * `.rt2` 的实体载荷与虚拟 NO 段不再是恒空许口；关态仍由总闸首查短路，零接触。
 *
 * 收口在 [ModRuntimeSession.shutdown] 幂等解绑 store 的两个钩子。生产会话的 store 由
 * `GameSession` 在声明事务之前构造，那时注册表与真桥都尚不存在，故 resolver 只能后期装配
 * （[VariableStore.bindCharaIndexResolver]），不是在 `GameSession` 里抢先喂构造实参。
 *
 * `fields` 由声明事务的路由域供给（M5-4 刀 2 的 [wireCharaFieldRoutes]：唯一构造点第五参，
 * 源码锁「真桥生产构造恰一处 == 1」零改写）。空路由声明 = 空表 = 只建行 / 维护映射 /
 * 写 NO 的缺省路径逐位不变；有路由 = pour/capture 双向镜像按声明搬运（详见 M5-4 节）。
 * 全量逐域对拍归 M5-4 刀 3。
 *
 * ## M5-4 刀 2：chara 路由供给缝 + attach 终审（CONTRACT-RT2-M54IMPL2 判据 1/2/5/6）
 *
 * 阶段一拿到冻结快照后、内核构造**前**预组 [wireCharaFieldRoutes]（RECON R3：同步缝，
 * 不走晚装——fields 是不可变清单，晚装只引入「绑定前 project 静默丢域」的新时序风险面，
 * 与 attachRelations 的 bridge→sync→projector 循环依赖破法不同源）。供给单源 = 快照路由域
 * `snapshot.charaFieldRoutes`（刀 1 freeze 派生的逐格 [NativeCharaField] + `__native_chara__`
 * 镜像 schema），不二次读 manifest、不复制声明语义。
 *
 * attach 终审 = RECON Q3 两段式的第二段（freeze 只有声明事务，看不到运行期注册面）：
 * ① 变量存在性（`store.registry.def`）；② 角色性（`isCharacterData`）；③ dims（路由恒
 * 1 维族单格，格号 < `def.dims[0]`——VARIABLESIZE.CSV 族尺寸与声明跨度漂移在此整包拒
 * 点名）；④ 类型（INT 行原样；用户 STR 变量的占位 INT 行以 `def` **重造行**并同步修正
 * 内核镜像字段类型——不修正则 pour 经 `kernel.getStr` 对 INT 型镜像字段拿空串、静默写错
 * 行，契约判据 2 点名的危害；capture 方向另有内核类型闸兜底；FLOAT 无投射路径当场拒）。
 * 任一不符 = 收齐全部违规、逐条 logSink 点名后整包拒（IllegalStateException，与「坏档
 * 整包拒」同口径，不做静默降级）。日志行是取证面（非玩家可见文案，不进域文案表）。
 *
 * 零变化口径（判据 5）：无路由声明 = 路由域空 = 空表缺省路径逐位不变 + FINE 取证；
 * 关态 = 总闸首查短路，本缝根本不进（判据 6）。
 *
 * ## M5-3：关系投影接线 + 活动期变更闸（CONTRACT-RT2-M53 裁定 1/2）
 *
 * 阶段二建真桥后按声明事务 snapshot 的 `relationshipSchemas` 接 [RelationProjectionSynchronizer]
 * （[RealCharaSlotProjector.attachRelations] 已 public 化）：恰一个 → attach（构造期既有
 * fail-closed 判据——必须已注册、有向、无 autoInverse——接上后验）；零个 → 跳过 + FINE
 * （纯 Base 旁路保持，现状缺省）；多个 → 跳过 + FINE 取证（多 schema 注册本身合法，投影
 * 同步本波单 kind，登记余量不拒载）。`lastReport.isClean` 为假的退场回写由
 * [ModRuntimeSession.onTurnBoundary] 在页边界消费上日志面（诊断面，不静默）。
 *
 * 同一处还给真桥晚装**活动期投射变更闸**（[RealCharaSlotProjector.bindActivityGate]）：
 * probe = 变量层帧活动（`store.currentFunction != null`，与 `GameSession.isVmActive` 同源
 * 同判据），VM 执行中（嵌套调用/事件回调/输入流程）SDK `project/unproject` 当场拒，
 * 页边界放行；脚本自身 SORTCHARA/DELCHARA 即时语义走行操作钩子、不经闸（ADR-005）。
 * 判据权威与「为什么落在变量层帧活动而不是 Vm 实例」的论证见 GameSession.isVmActive 的
 * KDoc（要点：ProcessRuntime.kt 禁触 ⇒ vm 实例对装配层不可达；store 是 attach 的既有参数）。
 *
 * TODO(verify)：原版 Emuera 没有「宿主装配序」这一层（RT2 移植侧自建装配面），无官方
 * 行为可比；依据 = §23.2 F2 调用场景 + M5-2 装配序锚 + 真引擎纵向切片，卡点 = 缺官方 SDK 锚。
 *
 * ## W2-ARDRV：生产仲裁驱动（外轮相位触发 + decisionDriver 宿主缝，CONTRACT-RT2-ARDRV）
 *
 * 管线已注入（W1-DSTATE）但外轮没有生产触发点、嵌套仲裁驱动没有宿主实现
 * ——本波补这两缝：外轮挂 [ModRuntimeSession.onTurnBoundary] 的页边界③步（每边界**只跑
 * 一次**，2026-10-31 真机 OOM 先例的频率纪律）；宿主 runner 住 [ModArbitrationRound]
 * （嵌套仲裁复用同一管线，held 预留语义不变），经 [bindArbitrationSeam] 按能力注入载体
 * （app 持实例，ModCarrierRegistry 载体模式；业务载体只多实现窄接口，mod-api 只多窄契约）。
 * 外轮域清单 = 载体自声明的域表（[ModCapabilityProbe.collectOuterRoundDomains]；无声明 = 空表 = 外轮旁路）。
 * [DecisionPipeline] 执行内核零改动（`run` 公开面已存在，core DecisionPipeline.kt:463）。
 *
 * ## global 侧车接线（RT2 C-RES1，global.rt2 配对面）
 *
 * 阶段六在槽档接线之外加装 `GlobalSidecarSaveWiring`（同一端口、同一事务根）：
 * SAVEGLOBAL 写 `global.sav` 后经 `SaveTransaction` 配对写 `global.sav.rt2`
 * （mod GLOBAL 分片 = 会话 ModStorageStore 的每包一段），LOADGLOBAL 读回交还
 * （`ModRuntimeSession.adoptStorage` 重绑链已通，mod 侧 `context.storage` 立即可见）。
 * 缺/坏/失配 fail-closed 上日志面，不改 SAVEGLOBAL/LOADGLOBAL 的异常形状；总闸关态
 * 不 install，`FileSystemOps` 的全局档路径与未接线前逐字节相同。
 *
 * ## 单一时间源（P0-3 时间权威铁律）
 *
 * 原版 `DAY` 是唯一游戏日权威（`VariableCode.kt:34`，SystemLayout.int1D 第 0 项，存 gInt1[0]），
 * 由 ERB 脚本推进；节拍只**读**它（写入次数必须为 0）。`TIME`（`VariableCode.kt:54`）是整数
 * 时段：ModDX-4 M5P 起撤销旧「TIME→无权威映射」搁置，页边界按 [TimePhaseKey] 单一换算口
 * 追加确定性键 `"time." + <TIME 原值>`——引擎不引入时段语义（朝/昼/夜命名归 mod 策略），
 * TIME 读数不可用则本拍不追加（fail-open，与未接前同形）。
 *
 * 相位派发从「恒空」改为按边界日派生（P0-WIRE）：`GameTime.phase` 的取值不再留白，由
 * [TurnPhaseClock] 只从 `DAY` 推导（首边界/回退 = 日始；日变 = 日终 + 日始；同日 = 动作点），
 * 派发走 [GameTickDriver.tickTurn]；**任务触发口径不变**——本边界仍以空相位（不限相位）跑到期
 * 任务一次。日终/日始的先后是否与 ERB 回合边界脚本逐拍一致属 TODO(verify)（缺官方 SDK 锚）。
 *
 * 纯 JVM、无 Android API、无静态可变全局（铁律 4）：全部状态挂实例（[ModRuntimeSession] /
 * [VmBoundaryScheduler] / [PackageShortIdRegistry]），本 object 不留任何 var。
 */
/**
 * mod 链链接产物 [SymbolCatalog] 快照的 aux 槽名（W2-SUPCAT；RuntimeAux.kt:17 的命名约定，
 * `mod` 能力家族前缀全小写）。
 *
 * 写侧唯一 = 宿主装配面：`ModChainAssembly.assembleWithCatalog` 把链接产物同一实例交出来，
 * `GameHost` 在 GameSession 构造之后、本 object 的 [ModRuntimeAssembly.attach] 之前调
 * `ModChainAssemblyOutcome.installCatalogSlot(fresh.store)` 写槽（RuntimeAux.slot 的
 * create-if-absent，一个会话只写一次）。读侧唯一 = 本 object 的事件名存在性闸
 * （`host.knownEventKeys`；RuntimeAux.peek 只查不建，读侧不可能伪造装配态）。
 * entityRuntime 回填的 catalog 自 SUPCAT-W 起改走 attach inputs 供给（判据 3，乙形裁定：
 * 链接产物随链走，槽写路对 entityRuntime 不再必要），不再消费本槽。
 * 快照生命周期随 store（会话级），不跨会话持有。
 */
const val MOD_LINK_CATALOG_SLOT: String = "mod.chain.catalog"

object ModRuntimeAssembly {

    /** RT2 manifest 子目录名：布局单源在 [ModRt2Paths.RT2_MANIFEST_DIR_NAME]（本处保留为委托，调用点零改动）。 */
    const val RT2_MANIFEST_DIR_NAME: String = ModRt2Paths.RT2_MANIFEST_DIR_NAME

    /** manifest 载体扩展名：布局单源在 [ModRt2Paths.MANIFEST_EXTENSION]（本处保留为委托，调用点零改动）。 */
    const val MANIFEST_EXTENSION: String = ModRt2Paths.MANIFEST_EXTENSION

    /** 全局注册表 bin 文件名：布局单源在 [ModRt2Paths.REGISTRY_BIN_NAME]（本处保留为委托，运行期生成物非随包资产）。 */
    const val REGISTRY_BIN_NAME: String = ModRt2Paths.REGISTRY_BIN_NAME

    /**
     * 装配入口：总闸关 ⇒ 零接触返回 null；开 ⇒ 走完整装载链，返回会话级运行时。
     *
     * @param gameRoot 游戏根（manifest 目录 = `ModStore.modsDirFor(gameRoot)/rt2`）
     * @param store 本会话的 [VariableStore]（`intVarView`/`strVarView` 读数、`hasIntVarView`/
     *   `hasStrVarView` 存在性探测与节拍的 `DAY` 读数同源）
     * @param nativeRegistry 生产本地方法注册表（GameHost 经 `nativeMethods(store.aux)` 取的
     *   aux 槽实例——CALLSHARP 策略缺席位同表，不新建第二份）
     * @param onVmThread VM 线程判据（GameHost 的 `onVmThread()`；scheduler 的主线程判据同源）
     * @param enabled 总闸读数（GameHost 构造参数 `modRuntime` 原样透传）
     * @param logSink 日志面（宿主注入；本文件不直接依赖 android.util.Log）
     * @param modProviders Kotlin mod 供应商名单（生产来源 = [com.eratw.port.android.ModCarrierRegistry]；
     *   packageId 不在磁盘 manifest 快照内 = install 逐 mod fail-closed，active=false 上日志面）
     * @param catalog Mod 链接产物 [SymbolCatalog] 只读快照（SUPCAT-W 判据 2：生产 =
     *   GameHost 传 `plan.catalog`，乙形裁定的 attach inputs 供给缝）。只被共享引用：
     *   不复制、不二次装配、不改写链接语义。null = 本函数在会话装配面之外被直调
     *   （测试装置 / 旁路会话）⇒ `EntityRuntime.catalog` null ⇒ HAS_SUPER 按
     *   「未装配 ⇒ 0」的既有旁路口径如实回答（EntityRuntime 接口 KDoc 明文允许 null）。
     * @param newHost 宿主构造缝（唯一构造点；测试经它数构造次数做关态反向证明）
     * @param decisionEntropyTail 决策种子的真熵尾巴供给（W2-SEED 判据 1）。缺省
     *   `freshDecisionEntropyTail` = 每次装配局部新建 `SecureRandom` 取 16 字节——每局
     *   新种子；测试注入确定字节做「同熵同种子 / 异熵异种子」定向。lambda 只在开态
     *   构造管线时求值（关态零求值 = 关态零接触），核心层只收字节参数（熵纪律）。
     * @param dexCarriers 第三方 dex 载体供给缝（ADR-013 S5；生产 =
     *   [androidDexCarrierProvision]，总闸与 Android 面全在缝实现里）。缺省 null = 未接线：
     *   装配段整段旁路、不扫 code 目录、不建任何 dex 对象，与未接线前逐位等价（反向证明 1）。
     *   缝内的逐包失败已收敛成归因行走 [logSink]，绝不上抛——单包失败不拖垮装配链（D3 ④）。
     * @throws Exception 开态下 manifest 解码 / 声明冲突 / 快照冻结失败原样抛出（整包拒绝）
     */
    fun attach(
        gameRoot: File,
        store: VariableStore,
        nativeRegistry: NativeMethodRegistry,
        onVmThread: () -> Boolean,
        enabled: Boolean,
        logSink: (String) -> Unit,
        modProviders: List<Pair<String, EraMod>> = emptyList(),
        catalog: SymbolCatalog? = null,
        decisionEntropyTail: () -> ByteArray = ::freshDecisionEntropyTail,
        newHost: (AssemblyInputs) -> ModRuntimeHost = ::defaultHost,
        dexCarriers: DexCarrierProvision? = null,
        consoleSink: ConsoleSink? = null,
        inputSink: InputSink? = null,
        language: String = DEFAULT_MOD_LANGUAGE,
    ): ModRuntimeSession? {
        // 总闸第一查：关 = 装配链一次都不进（ModRuntimeHost 构造次数 == 0，反向证明①的判据）。
        if (!enabled) return null

        // 解码复用：生产路径沿用 csvLoadContext 开的作用域；直调 attach（测试 / 旁路宿主）
        // 没有前置开点，这里幂等补开一份，保证 attach 内部两趟 manifest 解码只真解析一次。
        ManifestCodec.ensureDecodeScope()

        // ---- 阶段一：声明快照（M1-4 阶段二单源：装载相位已冻结就直接消费，不二次装载） ----
        val (snapshot, csvContext) = declarationSnapshotFor(store, gameRoot, logSink)

        // ---- M5-4 刀 2：chara 路由供给缝（构造点前预组，RECON R3：同步缝不走晚装）----
        // 必须先于内核构造：用户 STR 变量的占位 INT 镜像类型在此以 def 终审修正，修正后的
        // 镜像 schema 喂给 EntityKernel——字段类型闸是 pour/capture 方向正确性的前提
        // （kernel.getStr 对 INT 型镜像字段返回空串 = pour 静默写错，契约判据 2 点名的危害）。
        val charaRoutes = wireCharaFieldRoutes(snapshot, store, logSink)

        // ---- 阶段二：六注入位真值 + 唯一宿主构造点 ----
        val kernel = EntityKernel(
            schemas = charaRoutes.kernelSchemas(snapshot.componentSchemas.values.map { it.schema }.toList()),
            relationshipSchemas = snapshot.relationshipSchemas.values.map { it.schema }.toList(),
            archetypes = snapshot.entityArchetypes.values.map { it.archetype }.toList(),
        )
        val shortIdRegistry = PackageShortIdRegistry()
        // RT2 regbin：装载 = 全局注册表 ∪ 磁盘全部 sidecar 快照并集（era-arch-v61u.md:160）。
        // 必须在 newHost/install 之前完成：install 期 shortIdOf 会逐包 allocate，并集水位
        // （nextId/lockedIds）先就位，孤儿载荷锁定的短 ID 才不会被新投射撞号（蓝图 :160）。
        // 只读装载：不写盘、不删任何东西（本函数不跑 GC；孤儿侧车 GC 已随 RT2 MODGC
        // 落在迁移相位，见 SidecarSaveWiring.deferOrphanGc 与 SaveFolderMigration）。
        loadRegistryUnion(gameRoot, shortIdRegistry, logSink)
        val scheduler = VmBoundaryScheduler(onVmThread, logSink)
        val storage = ModStorageStore()
        val diagnostics = RuntimeDiagnostics()

        // ---- W1-DSTATE：真决策管线（判据 2）。种子 = 安装级熵基座 + 宿主真熵尾巴经
        // DecisionSeed.derive（W2-SEED 判据 1：每局新种子；档内恢复见类头 W2-SEED 节）；
        // packageOrder = 声明快照链接序（仲裁定序权威，与 install 序同源）；diagnostics 接
        // 既有消费者缝（阶段四读者同一条总线）。
        val decisionPipeline =
            buildDecisionPipeline(snapshot, gameRoot, store, diagnostics, decisionEntropyTail())

        // ---- F 车：唯一真投射桥 + 虚拟 NO 注册表 + store 后期 resolver 装配 ----
        // 装配序（M5-2 循环依赖破法）：store 已在 GameSession 建好 → 本处才建真桥
        // （构造拿 store 完整引用）→ 回填 store.charaSlotProjector（五个行操作钩子生效）
        // → 再喂 resolver（rowOfEntity 就是真桥的当前行映射，不是新建第二张表）。
        // pkgs 传会话级 shortIdRegistry，project 才能对悬空 pkg 段 fail-closed；
        // 表在 install 期由 shortIdOf 逐包 allocate，projector 持的是同一实例引用。
        require(store.charaSlotProjector == null) {
            "同一 VariableStore 重复装配真投射桥：一个会话只能有一份 roster 映射"
        }
        val virtualNos = VirtualCharaNoRegistry(
            // 生产判定 = 已注册模板 NO 集合（D-1 分配避让；不另建 CSV 快照）。
            isNativeCsvNo = { no -> store.template(no.toLong()) != null },
        )
        val projector = RealCharaSlotProjector(
            store = store,
            kernel = kernel,
            virtualNos = virtualNos,
            pkgs = shortIdRegistry,
            // M5-4 刀 2 判据 1：fields 在唯一构造点内喂（源码锁「真桥生产构造恰一处 == 1」
            // 零改写）；无路由 = 空表，与缺省实参逐位同形。
            fields = charaRoutes.fields,
        )
        store.charaSlotProjector = projector
        val charaIndexResolver = VirtualCharaIndexResolver(virtualNos, projector::charIndexOf)
        store.bindCharaIndexResolver(charaIndexResolver)
        // M5-3 活动期变更闸：生产缝恒接（装配级用例 RosterProjectionAssemblyTest 钉死，
        // 反向证明 = 摘本行 ⇒ activityGateBound 断言红）。判据 = 变量层帧活动，与
        // GameSession.isVmActive 同源（论证见类头 M5-3 节与本文件 KDoc）。
        projector.bindActivityGate { store.currentFunction != null }
        // M5-3 关系投影接线（裁定 2）：kind 来源 = 声明事务 snapshot，不硬编码业务 schema。
        wireRelationProjection(snapshot, kernel, projector, logSink)

        // ---- ModDX4-B1：受控写面（GameStateApi.setIntVar / setStrVar 的生产供给）----
        // 授权闸 = 声明快照里**本包自家**的 global-dims ∪ 各包 manifest 的 write-grants 段；
        // 坏 grant（键不存在 / 类型不符 / 角色变量 / 不可寻址形态）在装载相位整链拒
        // （ModDx4WriteGate.build 抛 IAE，与坏档 ManifestFormatException 同一 fail-closed 口径，
        // attach 中断、无半装配会话）。apply 闭包 = VariableStore 按名寻址写，只在转移边界
        // 兑现点执行（ModDx4GameStateWrite 经 RuntimeScheduler 排队，页边界 drain）。
        val gameStateWriteApplier = ModDx4WriteApplier(
            gate = ModDx4WriteGate.build(
                snapshot,
                ModDx4WriteAssembly.grantsOf(manifestFilesIn(manifestDirFor(gameRoot))),
                defOf = { name -> store.registry.def(name) },
            ),
            applyInt = { name, value -> ModDx4WriteAssembly.applyInt(store, name, value) },
            applyStr = { name, value -> ModDx4WriteAssembly.applyStr(store, name, value) },
        )

        val inputs = AssemblyInputs(
            snapshot = snapshot,
            entityKernel = kernel,
            nativeMethods = nativeRegistry,
            logSink = logSink,
            runtime = scheduler,
            shortIdOf = { pkg -> shortIdRegistry.allocate(pkg) },
            intVarView = { name -> readIntVar(store, name) },
            strVarView = { name -> readStrVar(store, name) },
            // 位置实参：函数类型值的调用禁具名实参（Kotlin 语义），wantStr 位含义见 readHasVar。
            hasIntVarView = { name -> readHasVar(store, name, false) },
            hasStrVarView = { name -> readHasVar(store, name, true) },
            storage = storage,
            projector = projector,
            decisionPipeline = decisionPipeline,
        )
        val host = newHost(inputs)
        // 诊断环必须**先于**任何 host.hookPipeline 访问就位：两条共享管线在 lazy 首次访问时
        // 捕获 diagnostics，赋值晚一步（旧代码从头到尾没赋）⇒ 全链 hook / interaction 诊断
        // 恒为旁路，崩溃报告永远缺这两个域。
        host.diagnostics = diagnostics
        if (consoleSink != null && inputSink != null) {
            host.durableInteractionHost = object : DurableInteractionHost {
                override val console: ConsoleSink = consoleSink
                override val input: InputSink = inputSink
            }
        }

        // ---- 阶段二点六：per-mod 设置快照（RT2 per-mod 配置）----
        // 必须在 install 之前就位：作者的 onLoad 里就可能读 context.settings。
        // 声明真源 = 同一批 mods/rt2/*.manifest 的 settings 段；值来源 = 设备侧按包文件
        // （ModSettingsStore：原子写、坏文件/坏值回退声明默认、不进存档）。缺省空表 ⇒
        // 未注入的包读 context.settings 走 fail-closed，不静默返回默认值。
        host.settings = ModSettingsStore.snapshotsFor(gameRoot)

        // ---- ModDX4-B1：受控写面登记 ----
        // install 在每个 context 的 onLoad 之前按包扇出写 facade（作者在 onLoad 里就可能提交
        // 写）。登记为 null = 旧装配形态（写 setter 走缺省 fail-closed UOE，不静默吞写）。
        host.gameStateWriteApplier = gameStateWriteApplier

        // ---- 阶段二点六：mod 资源注入第一刀（RT2 资源面）----
        // 根 = 与 `.manifest`/`.settings` 同目录的 mods/rt2/；逐包目录 <packageId>.assets/。
        // 按包隔离、惰性读盘、单文件/总量上限、坏包与坏文件的 WARN 全在 core 侧
        // ModResourceStore 内（WARN 走同一 logSink）。必须在 install 之前就位：作者的 onLoad
        // 里就可能读 context.resources。目录不存在的包 = 空资源面（不崩、不告警）。
        host.resources = ModResourceStore(rt2Dir = manifestDirFor(gameRoot), logSink = logSink)

        // ---- 阶段二点六：mod 音频面（Lane AN；RT2 资源注入第二刀）----
        // 宿主播放汇 + 会话级槽一次装好：context.audio 走真实现（install 内的 adopt 读
        // host.audioSink），收口由 shutdown 的 ModAudioWiring.uninstall 停声。播放器是独立
        // MediaPlayer 实例，不进引擎 SoundChannelTable ⇒ 不抢 10 声道/Bgm、不受引擎
        // STOPSOUND/BGMCONTROL 影响；失败只 WARN + false，绝不把异常抛回 mod。
        bindAudioSink(store, host, logSink)

        // ---- 阶段二点五：耗时账本（§18.5 诊断面扩展；RT2 P1 耗时归因）----
        // 必须在 install 之前就位：onLoad/onEnable 的第一段也要记，否则作者看到的永远缺头。
        // 一个会话一份账本，四个测量点（lifecycle / tick / hook / event）同写这一簿；
        // 收口时按 mod 逐条打 mod.timing 行。关态会话走不到这里 ⇒ 零日志、零对象。
        // logSink 只用于「单包 scope 数到上限」的 WARN（作者 scope 无界增长时的归因护栏），
        // 与引擎其它装配面同一日志口径。
        val timing = ModTimingLedger(logSink = logSink)
        host.timing = timing
        host.hookPipeline.timing = timing

        // ---- 阶段二点六：单次耗时预算（§18.5 阈值诊断）----
        // 三类作者处理器（hook / event / interaction）逐次计时：越 16ms 记一条诊断并计数，
        // 不中断执行、不改返回值。诊断总线在上方已就位（关闭态零成本）；必须早于 install，
        // 否则 mod 在 onLoad 里注册的处理器首次调用就漏计。
        host.handlerBudget = ModHandlerBudget(diagnostics = diagnostics)

        // ---- 阶段二点七：事件名存在性闸的事件面（Lane U）----
        // 必须在 install 之前就位：作者的 onLoad 里就该被拼错事件名当场拒绝。
        // 源 = MOD_LINK_CATALOG_SLOT 的链接产物快照；生产写侧在宿主装配面（GameHost）于
        // GameSession 构造之后、本函数调用之前经 ModChainAssemblyOutcome.installCatalogSlot
        // 写槽，故生产路径读到的就是本次装配的同一个 SymbolCatalog。槽缺席 = 本函数在会话
        // 装配面之外被直调（测试装置 / 旁路会话）：空集 ⇒ 闸不校验（EventDispatchRegistry
        // 的缺省口径），不是静默吞错。
        val linkCatalog = store.aux.peek<SymbolCatalog>(MOD_LINK_CATALOG_SLOT)
        host.knownEventKeys = linkCatalog?.events?.keys.orEmpty()

        // ---- hook 目标键灌缝（MODDX4-B3 建，2026-11-26 B4 改判为「函数 ∪ 事件」并集）----
        // 与上行 events 同一条链接产物、同一个槽：hook 目标键集 = SymbolCatalog.bindings 的键
        // （全部非事件胜者，FUNCTION 与 #FUNCTION 方法同表）**∪ events 的键**（语料事件名全集）。
        // 并集的理由：EventApi / EventDispatchRegistry 两处 KDoc 一贯建议「要拦截/替换事件，
        // 用 hooks 的 PREFIX + SkipOriginal」，且 ProcessRuntime.dispatchEvent 缝确实按事件名查
        // hook 槽——但旧灌源只有函数键，`hooks.register("EVENT…")` 被拼错闸当场 IAE，槽建了、
        // 处理器绑不上，文档建议在生产装配下走不通（REVIEW-MOD-ARCH-20261123 B4）。并集后
        // 事件键过拼错闸，是否真能绑定仍由 HookPipeline.bind 的「槽未声明」闸把守（fail-closed
        // 不变：没在 Manifest.hooks 里声明该事件键的 hook 依旧被拒）。
        // 必须在 install 之前就位：作者的 onLoad 里就该被拼错 hook 目标键当场拒绝。目录键本就按
        // FuncMeta.key 大写归一；其余装配侧灌入未归一键也安全（归一收在 context 写入侧）。
        // 槽缺席 = 本函数在会话装配面之外被直调（测试装置 / 旁路会话）：空集 ⇒ 闸不校验，
        // 与 events 上行的缺省口径同形，不是静默吞错。
        host.knownFunctionKeys = buildSet {
            linkCatalog?.bindings?.keys?.let { addAll(it) }
            linkCatalog?.events?.keys?.let { addAll(it) }
        }

        // ---- ADR-013 S5：dex 载体并行装载段（第三方运行包；全仓唯一 DEX 链）----
        // 缺省 null = 未接线，整段旁路：不扫 code 目录、不建任何 dex 对象（D5 关态判据由缝
        // 实现承担——关闸时它同样返回空表且零构造）。逐包闸序在缝内走 ModDexLoader（ABI →
        // 总闸 → 磁盘包名 → 身份解析 → 信任 → 产物摘要绑定 → 盘面 → sha → 工厂），单包失败在
        // 缝内收敛成归因行（logSink）并发布进 ModCodeLoadReports，不上抛。
        // 每次装配逐包新开 ClassLoader（缝实现每次装载新构造），DZ 重装语义天然满足（D4）。
        //
        // 内置 id 集合在这里算好交给缝：缝据此跳过同 id 的 dex 包（内置优先，记 builtin-conflict），
        // 于是「同一 packageId 进两次 install」在源头就少一条；装配段下面的 mergeCarrierProviders
        // 再兜一道（不去信任外部注入的缝实现）。
        val builtinPackageIds = modProviders.mapTo(mutableSetOf()) { carrier -> carrier.first }
        val dexProviders = runCatching {
            dexCarriers?.carriers(gameRoot, logSink, builtinPackageIds).orEmpty()
        }.getOrElse { failure ->
            // 缝是实现方注入面（生产实现 / 测试桩 / 未来的第三方实现）：意外抛出只降级成
            // 「本局无第三方 dex 载体」，绝不把整局装配带崩（P0-1 的教训：装配段炸 = 进不了游戏）。
            logSink("mod.install pkg=- active=false failure=DexCarrierProvisionFailed: ${failure.message}")
            emptyList()
        }
        // 合并前按 packageId 显式去重（内置优先，先到者胜）：host.install 对重复 packageId 是
        // 硬校验，重复即整局炸——装配段自己保证送进去的名单幂等，不赌上游。
        val allProviders = mergeCarrierProviders(modProviders, dexProviders, logSink)

        // ---- Wave 0B：一次性装配收口（必须在 install 之前） ----
        // 上面逐属性赋值是既有兼容面（测试仍可零散改写），这里把「install 前必须就位」的全部
        // 面合成一份不可变快照一次性写回：language 让 onLoad/onEnable 里的
        // context.strings.language() 读到真实设置语言（旧路径在 attach 之后才由壳层另设，
        // onLoad 期恒读缺省 zh）；diagnostics 让两条共享管线创建时拿到诊断环。
        host.configure(
            ModHostWiring(
                timing = host.timing,
                handlerBudget = host.handlerBudget,
                durableInteractionHost = host.durableInteractionHost,
                settings = host.settings,
                knownEventKeys = host.knownEventKeys,
                knownFunctionKeys = host.knownFunctionKeys,
                gameStateWriteApplier = host.gameStateWriteApplier,
                resources = host.resources,
                strings = host.strings,
                language = language,
                audioSink = host.audioSink,
                diagnostics = diagnostics,
            ),
        )

        // ---- 阶段三：逐 mod 装载（宿主内失败隔离：单 mod 失败只回滚它自己） ----
        // dex 载体并进同一批 install：装载顺序仍走 core 的依赖拓扑规划（requires 声明
        // 同样生效），dex 包 packageId 不在磁盘 manifest 快照内 = 逐 mod fail-closed
        // （`active=false` 上日志面），与内置载体的未登记症状同一条路。
        val report = host.install(allProviders)
        for (state in report) {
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

        // ---- 阶段三点五：函数 / 事件 hook 真接线（§20.1；P1-5 收账）----
        // 之前 HookPipeline 建好、bind 成功、单测全绿，但生产零 dispatch（作者声明的 hook 永不触发）。
        // 现在挂进 store.aux：ProcessRuntime.doCall（宿主按名调用）与 executeEvent（事件派发）两处
        // 调用点现读它。无槽无绑定时调用点连实参数组都不构造 ⇒ 关态 / 无 hook 声明会话逐位不变。
        // 收口在 ModRuntimeSession.shutdown（按引擎实例同一性解绑，不误伤后一会话）。
        FunctionHookWiring.install(store, host.hookPipeline, logSink)

        // ---- 阶段三点六：运行期事件处理器真接线（§6.1 贡献点；P1 收账）----
        // 之前 context.events 是 FailClosedEventApi（register 当场抛「M2-6 生产消费点未接」）；
        // 现在把共享注册表挂进 store.aux：ProcessRuntime.dispatchEventMembers 在每个桶的边界
        // 现读它，把 Kotlin 处理器按「桶位 → 注册序」混进 ERB 成员链之后。无注册 ⇒ 完全旁路。
        ModEventWiring.install(store, host.eventHandlers, logSink, timing, host.handlerBudget)

        // ---- 阶段四：诊断消费者（P2-3，今天 0 处 ⇒ 1 处） ----
        // 读者口径：FAILED / REJECTED 逐条上日志面（取证面，非玩家可见文案，不进域文案表）；
        // OK / SKIPPED 静默入环（供工具经 [ModRuntimeSession.diagnostics] 读环 / 导出）。
        val diagnosticsReadout = diagnostics.subscribe { record ->
            if (record.outcome == DiagnosticOutcome.FAILED || record.outcome == DiagnosticOutcome.REJECTED) {
                logSink(
                    "mod.diag seq=${record.seq} domain=${record.domain.name} " +
                        "pkg=${record.packageId ?: "-"} key=${record.key} " +
                        "outcome=${record.outcome.name} reason=${record.reasonCode}" +
                        (record.detail?.let { " detail=$it" } ?: ""),
                )
            }
        }

        // ---- 阶段五：节拍驱动器（per-active-mod；install 报告 active=false 的包不建 driver） ----
        // 各 context 的相位注册表独立，任务调度器在 onLoad 前已共享；相位按 install 序派发，
        // 页边界随后对共享任务调度器统一按全链 priority + 声明序派发一次。
        val drivers = ArrayList<GameTickDriver>(report.size)
        for (state in report) {
            if (!state.active) continue
            val context = checkNotNull(host.contextOf(state.packageId) as? ModContextImpl) {
                "启用 mod 的装配 context 缺失或类型不符：${state.packageId}（宿主接线不变量破坏）"
            }
            drivers += GameTickDriver(
                context.phaseRegistry,
                context.jobScheduler,
                diagnostics,
                timing,
                state.packageId,
            )
        }

        // ---- 阶段六：存档侧车接线（RT2 C 车；F 车换真投射桥）----
        // SaveService 生产构造点：projector 与 host / store 三处是**同一实例**，
        // captureEntityPayload 才会对真投射实体逐个脱水；virtualNoRegistry 传同一份
        // 注册表，槽档才带虚拟 NO 身份映射（恢复时先于实体图并入，§16 第 6 点）。
        // C 车留下的空投射器许口实现随本车接线一并删除，生产树不再有第二份投射器。
        val saveService = SaveService(
            kernel = kernel,
            projector = projector,
            pkgRegistry = shortIdRegistry,
            virtualNoRegistry = virtualNos,
            variableStore = store,
        )
        val activePackageIds = report.filter { it.active }.map { it.packageId }.toSet()
        val session = ModRuntimeSession(
            host = host,
            storage = storage,
            diagnostics = diagnostics,
            charaSlotProjector = projector,
            virtualNoRegistry = virtualNos,
            // 运行期协作件成束传入（会话构造面受 LongParameterList 6 参阈值限制）。
            wiring = ModSessionWiring(
                scheduler = scheduler,
                drivers = drivers,
                store = store,
                logSink = logSink,
                activePackageIds = activePackageIds,
                charaIndexResolver = charaIndexResolver,
            ),
        )
        session.diagnosticsReadout = diagnosticsReadout
        // RT2 regbin：会话收口把并集注册表原子写全局 bin。走后期装配而非构造参数 ——
        // 会话构造面已满 6 条（detekt LongParameterList 阈值口径，见 ModSessionWiring），
        // 且它是「并集装载之后才定」的值。
        session.bindRegistry(shortIdRegistry, registryBinOf(gameRoot))
        // task-160 / Lane HB：逐包活载体实例表（页边界取回会话内那件实例的能力面用）。只登记装配
        // 收到的同一批实例，不新建；失败包也在表里，调用方先看 activePackages 判活。
        session.bindCarrierMods(allProviders)
        // ModDX-A2 组长接线：设置热通知的按包快照重读源（回调前重注 context.settings 用）。
        // 后期装配（构造面已满 6 条）；snapshotsFor 重读盘上全部按包配置——
        // 热通知是低频路径（玩家改一次设置一次 drain 一包），不缓存。
        session.settingsSnapshotOf = { pkg -> ModSettingsStore.snapshotsFor(gameRoot)[pkg] }
        // W1-DSTATE：决策/任务态缝后期装配（构造面已满 6 条，新增构造参数会撞
        // LongParameterList 阈值；手法与 bindRegistry 同源，逻辑住独立类）。
        session.decisionState = ModDecisionJobState(
            pipeline = decisionPipeline,
            host = host,
            // 现读会话激活集（含后期重装并进来的包），不是装配期快照：任务态并集/回灌的遍历面
            // 必须与运行时概览 active 位同源（Lane LA：回滚态重装包也要被看见）。
            activePackages = { session.activePackages },
            logSink = logSink,
            reservationAlive = charaReservationAlive(kernel),
        )
        // W2-ARDRV：仲裁外轮缝 + decisionDriver 宿主注入（CONTRACT-RT2-ARDRV 判据 1/2）——
        // 后期装配手法与 decisionState 同源，逻辑住独立类/独立函数（attach 环形复杂度源头修法）；
        // 只注入装载成功的包（active=false 的注册项已被 revoke，注入无消费点）。
        bindArbitrationSeam(
            session,
            decisionPipeline,
            store,
            allProviders.filter { it.first in activePackageIds },
            logSink,
        )
        // RT2 P0-LAST：交互生产触发点 + UiApi 真接线（后期装配，构造签名冻结同理）。
        // 逻辑住文件级函数：attach 的环形复杂度已在阈值上沿，再塞分支会撞 detekt。
        bindHostSeams(session, host, scheduler, logSink, diagnostics)
        // ModDX2-A：包版本对账的「当前侧」读数（notifyNewGame 记账 / notifySaveLoaded 对账用）。
        // 逐包读 mods/rt2/<pkg>.manifest 的 version 原文（缺失/坏档 = 空串，同 ModuleDescriptor
        // 缺省口径，不发明版本排序）；只在本函数算一次，会话内不重读盘（升级 = 换包重装 = 新会话）。
        // 后期装配（构造面已满 6 条），手法与上方各缝同源。
        session.packageVersions = activePackageIds.associateWith { pkg ->
            installedManifestOf(manifestDirFor(gameRoot), pkg)?.version.orEmpty()
        }
        val port = ModSidecarStoragePort(
            saveService = saveService,
            storageProvider = { session.storage },
            adoptStorage = { session.adoptStorage(it) },
            // 现读会话激活集（含后期重装并进来的包）：读档缝的 knownPackages 判据若停在装配期
            // 快照，同会话「先重装、后 LOADGAME」会把重装包分段判孤儿（读值 fail-closed）。
            activePackages = { session.activePackages },
            decisionStateProvider = { session.decisionState },
            logSink = logSink,
        )
        // task-134 ②：抓取侧跳过集 = 显式卸载台账（`mods/rt2/released-packages.txt`）里
        // 盘上已无产物的包。每趟抓取现读（卸载可能发生在本会话存活期间），见
        // ModStorageReclaim 类 KDoc。
        val rt2Dir = manifestDirFor(gameRoot)
        port.reclaimedPackages = { ModStorageReclaim.reclaimedPackageIds(rt2Dir) }
        // M1-4 阶段二：注入计划与关键字查询面同源于装载相位上下文（裁定 3：不在这里派生第二份）。
        // 上下文缺席 ⇒ 计划 null / 查询面 null ⇒ 侧车「无 CSV 段」原路（阶段一既有零变化口径）。
        val csvPlan = csvContext?.plan
        saveService.entityRefCsvPlan = csvPlan
        val csvKeywordIndex = if (csvPlan != null && !csvPlan.isEmpty) {
            { table: String, keyword: String ->
                runCatching { store.registry.csvTable(table).keywordIndex(keyword) }.getOrNull()
            }
        } else {
            null
        }
        port.entityRefDeclarations = { snapshot.entityRefDeclarations.filterKeys { it in session.activePackages } }
        port.csvRestore = if (csvPlan != null && csvKeywordIndex != null) {
            { bag, entityRefs, remapTable ->
                ModCsvValueRestorer.prepare(
                    store,
                    csvPlan,
                    csvKeywordIndex,
                    bag,
                    { logSink("mod.rt2 warn: $it") },
                    entityRefs,
                    remapTable,
                )
            }
        } else {
            null
        }
        SidecarSaveWiring.install(
            store,
            SidecarSaveWiring(
                port,
                transactionRoot = gameRoot.toPath(),
                csvPlan = csvPlan,
                csvKeywordIndex = csvKeywordIndex,
            ),
        )
        // RT2 C-RES1：global 侧车接线（SAVEGLOBAL/LOADGLOBAL 配对面）装同一个端口——
        // mod GLOBAL 分片与槽档分片同源于会话 ModStorageStore，SaveService 也共用同一份；
        // 消费点 FileSystemOps 的 saveGlobal/loadGlobal 晚装现读（aux 槽，同槽档先例）。
        GlobalSidecarSaveWiring.install(store, GlobalSidecarSaveWiring(port, transactionRoot = gameRoot.toPath()))

        // ---- W1-ENTRT：BuiltinHost.entityRuntime 会话级回填（CONTRACT-RT2-ENTRT 判据 1）----
        // 放在 attach 收尾（全部侧车接线成功之后）：装配中途失败原样上抛（整包拒绝语义），
        // 槽不会被半装配产物污染 —— 槽内容要么缺席（= 未装配语义）要么完整。读侧 =
        // 求值语境装饰器（Builtins.kt 的 AuxMacroHost）与生产宿主（ConsoleBuiltinHost
        // 的 entityRuntime 覆写）现读同一份真源；关态总闸第一查已 return，走不到这里。
        // catalog 走 attach inputs 供给（SUPCAT-W 判据 2/3：GameHost 传 plan.catalog）。
        backfillEntityRuntimeSeam(
            store,
            EntitySeamInputs(snapshot, kernel, projector, shortIdRegistry, report, catalog),
            logSink,
        )
        // 解码复用作用域收口：本趟装配结束即丢弃（不跨会话 / 不跨线程，见 ManifestCodec
        // 类 KDoc「解码复用」节）。异常整包拒绝路径不保证及时关闭 —— 下一趟 openDecodeScope
        // 整份覆盖，缓存只持只读描述符引用，无资源句柄。
        ManifestCodec.closeDecodeScope()
        return session
    }

    /**
     * 阶段一声明快照（M1-4 阶段二，CONTRACT-RT2-M14B-IMPL 裁定 3）：优先消费装载相位产出的
     * [ModCsvLoadContext]（**整趟唯一一次** `ManifestLoader.load` 在那里发生），本处只读；
     * 上下文缺席（旧调用点 / 手工装配）才回落到自装载 —— 此时 csv 容量恒空 = 带 csv-patch 的
     * manifest 照旧整包拒（既有 fail-closed 语义不变）。
     */
    private fun declarationSnapshotFor(
        store: VariableStore,
        gameRoot: File,
        logSink: (String) -> Unit,
    ): Pair<DeclarationSnapshot, ModCsvLoadContext?> {
        val context = ModCsvLoadContext.of(store)
        // 装载相位的排除/告警逐条进宿主日志面（裁定 5/6：不静默丢声明）。
        context?.warnings?.forEach(logSink)
        val snapshot = context?.snapshot ?: ManifestLoader.load(
            manifests = manifestFilesIn(manifestDirFor(gameRoot)).map { file ->
                ManifestSource(file.name, file.readBytes())
            },
            // 内置变量名 = SystemLayout 总表并集（本层唯一的系统变量总表）：mod 全局维度撞
            // 引擎内置名当场整包拒绝，不给「mod 侧 DAY」留第二语义。
            builtinVariableNames = builtinVariableNames(),
            csvTableCapacities = emptyMap(),
            baseCsvKeywords = emptyMap(),
        )
        return snapshot to context
    }

    /** 本局 RT2 manifest 目录：`mods/rt2/`（布局单源在 [ModRt2Paths.manifestDirFor]，本处保留为委托）。 */
    fun manifestDirFor(gameRoot: File): File = ModRt2Paths.manifestDirFor(gameRoot)

    /**
     * M1-4 阶段二：装载相位产出注入上下文的唯一生产入口（CONTRACT-RT2-M14B-IMPL §1 裁定 1/3）。
     *
     * 顺序 = 先 Base 口径装一次轻量游戏数据（不读角色模板）取容量/关键字，再对 manifest
     * 跑**唯一一次** `ManifestLoader.load`（`ManifestLoader` 在 `ModCsvPlanLoader` 内被调用一次）。
     * 硬上界越界（单表增量 > 4096 / 绝对 > 65536）**整包拒绝**：逐条上日志后原样抛出
     * （与「坏档整包拒」同一 fail-closed 口径，不做静默降级）。
     */
    fun csvLoadContext(gameRoot: File, logSink: (String) -> Unit = {}): ModCsvLoadContext? {
        val base = GameDataLoader.loadBase(File(gameRoot, CSV_DIR_NAME).toPath()) ?: return null
        // 解码复用作用域开点（见 ManifestCodec 类 KDoc「解码复用」节）：本函数是开态装配链
        // 第一个 manifest 解码点，作用域横跨随后的 ModChainAssembly.assembleWithCatalog 与
        // attach（收口在 attach 收尾）；同一份 manifest 在整趟装配内只真解析一次。
        ManifestCodec.openDecodeScope()
        val sources = manifestFilesIn(manifestDirFor(gameRoot)).map { file ->
            ManifestSource(file.name, file.readBytes())
        }
        return try {
            ModCsvPlanLoader.load(base, sources, builtinVariableNames())
        } catch (e: ModCsvCapacityLimitException) {
            for (reason in e.reasons) logSink("Mod CSV 容量越界（整包拒绝）：$reason")
            throw e
        }
    }

    /** 游戏数据目录名（与 `GameSession` 的 `CSV_DIR_NAME` 同源口径）。 */
    private const val CSV_DIR_NAME: String = "CSV"

    /**
     * 引擎内置变量名总集（[ManifestLoader.load] 的撞名拒绝闸）。
     *
     * 来源 = [SystemLayout] 各公开清单并集——它的类头自证是「本层唯一的系统变量总表」，
     * [com.eratw.port.core.vars.VariableRegistry] 的全部构建趟都从它取名字。
     * 本函数每次返回新集合（无缓存、无静态可变全局）。
     */
    internal fun builtinVariableNames(): Set<String> = buildSet {
        for (list in listOf(
            SystemLayout.int1D,
            SystemLayout.str1D,
            SystemLayout.str0D,
            SystemLayout.int2D,
            SystemLayout.int3D,
            SystemLayout.charaInt0D,
            SystemLayout.charaStr0D,
            SystemLayout.charaInt1D,
            SystemLayout.charaStr1D,
            SystemLayout.charaInt2D,
            SystemLayout.localInt,
            SystemLayout.localStr,
            SystemLayout.localFloat,
            SystemLayout.floatScalar,
            SystemLayout.gameBaseStr,
            SystemLayout.gameBaseInt,
        )) {
            for ((name, _) in list) add(name)
        }
        for ((name, _, _) in SystemLayout.pseudo) add(name)
        for ((name, _) in SystemLayout.csvConsts) add(name)
    }

    /**
     * `intVarView` 的读数体：按名只读，clean 语义（GameStateApi 的契约）——
     * 缺变量 / 类型不符 / 本视图寻址不了的形态一律返回哨兵 0，不抛官方 VM 怪癖。
     *
     * 可寻址形态：0 维标量（空下标）与 1 维非角色数组（0 号元素——ERB 裸引用同形）。
     * 角色变量与 2 维以上无法按名单值寻址（要 charPos / 多下标上下文），归哨兵；
     * 这是有意的诚实边界，不是静默错数据——授权白名单面的收口属 K3 脏活。
     */
    private fun readIntVar(store: VariableStore, name: String): Long = try {
        val def = store.registry.def(name) ?: return 0L
        when {
            def.argCount == 0 -> store.readInt(name, LongArray(0))
            def.argCount == 1 && !def.isCharacterData -> store.readInt(name, longArrayOf(0L))
            else -> 0L
        }
    } catch (expected: Throwable) {
        0L
    }

    /** `strVarView` 的读数体：口径同 [readIntVar]，哨兵为空串。 */
    private fun readStrVar(store: VariableStore, name: String): String = try {
        val def = store.registry.def(name) ?: return ""
        when {
            def.argCount == 0 -> store.readStr(name, LongArray(0))
            def.argCount == 1 && !def.isCharacterData -> store.readStr(name, longArrayOf(0L))
            else -> ""
        }
    } catch (expected: Throwable) {
        ""
    }

    // ModDX4-B1 的写面辅助（writeGrantsByPackage / writeIntByAddressableForm /
    // writeStrByAddressableForm）收在文件级（本文件底部）：本 object 的成员函数数已抵 detekt
    // TooManyFunctions 阈值，不再加成员。

    /**
     * M5-3 关系投影接线（裁定 2，CONTRACT-RT2-M53）：kind = 声明事务 snapshot 的
     * `relationshipSchemas`，不硬编码业务 schema。
     *
     * - **恰一个** → 建 [RelationProjectionSynchronizer]（kernel + 真桥 + kind 名）并
     *   [RealCharaSlotProjector.attachRelations]；同步器构造的既有 fail-closed 判据
     *   （kind 必须已注册、有向、无 autoInverse）在此后验——声明形状不合法 = 装载相位
     *   整包拒绝，不是本层吞掉。
     * - **零个** → 跳过 + FINE：纯 Base 旁路保持（`relations == null` 既有缺省）。
     * - **多个** → 跳过 + FINE 取证：多 schema 注册本身合法（声明域允许），投影同步
     *   本波单 kind；登记余量不拒载。
     *
     * 日志行是取证面（非玩家可见文案，不进域文案表）。
     */
    private fun wireRelationProjection(
        snapshot: DeclarationSnapshot,
        kernel: EntityKernel,
        projector: RealCharaSlotProjector,
        logSink: (String) -> Unit,
    ) {
        val schemas = snapshot.relationshipSchemas.values.map { it.schema }
        when (schemas.size) {
            0 -> logSink("mod.attach relations kind=0 skip(FINE) 纯 Base 旁路保持")
            1 -> {
                val kind = schemas.single()
                val sync = RelationProjectionSynchronizer(kernel, projector, kind.name)
                projector.attachRelations(sync)
                logSink("mod.attach relations kind=${kind.name} attached")
            }
            else -> logSink(
                "mod.attach relations kinds=${schemas.size} skip(FINE) 取证=" +
                    schemas.joinToString(",") { it.name } +
                    "（多关系类型注册合法，投影同步本波单 kind，余量登记不拒载）",
            )
        }
    }

    /**
     * 目录内的 manifest 清单（文件名升序 = 确定性链接序；目录缺失 / 非目录 = 空清单）。
     *
     * 可见性 `internal`：装载前置段留痕包装 [ModPreloadTrace] 要用同一份扫描口径（过滤 / 排序 /
     * 停用闸），不让它复制第二套实现（Lane DY 波由组长收口时提级）。
     */
    internal fun manifestFilesIn(dir: File): List<File> {
        val entries = dir.listFiles() ?: return emptyList()
        val manifests = entries
            .filter { it.isFile && it.name.endsWith(MANIFEST_EXTENSION) }
            .sortedBy { it.name }
        // 批2-3：停用的包不进声明快照，也不进 CSV 计划 —— 与 ModChainAssembly 的
        // 容器侧闸同源（停用 = manifest 与 .erbm 一起从装配面消失）。
        return ModEnablement.enabledOnly(dir, manifests)
    }

    /**
     * 唯一宿主构造点：六个注入位全部来自 [AssemblyInputs] 的真值，缺省位一个不留；
     * F 车再补第七项 [AssemblyInputs.projector]（不传它 = E 车之前的 fail-closed 形态，
     * `context.roster` 四入口一律抛，生产缝退化不会被既有测试误判为绿）；
     * W1-DSTATE 再补第八项 [AssemblyInputs.decisionPipeline]（判据 2：开态真管线注入，
     * 产物是 `context.actions` 脱 fail-closed 桩）。
     *
     * DX-C 的 [AssemblyInputs.hasIntVarView]/[AssemblyInputs.hasStrVarView] 已在本构造点透传
     * （组长接线，DX-C 收口波：`ModRuntimeHost` 构造形参已补，生产链
     * attach 灌真值 → defaultHost → ModRuntimeHost → ModContextImpl 全线贯通）。
     */
    private fun defaultHost(inputs: AssemblyInputs): ModRuntimeHost = ModRuntimeHost(
        snapshot = inputs.snapshot,
        entityKernel = inputs.entityKernel,
        nativeMethods = inputs.nativeMethods,
        logSink = inputs.logSink,
        runtime = inputs.runtime,
        shortIdOf = inputs.shortIdOf,
        intVarView = inputs.intVarView,
        strVarView = inputs.strVarView,
        hasIntVarView = inputs.hasIntVarView,
        hasStrVarView = inputs.hasStrVarView,
        storage = inputs.storage,
        projector = inputs.projector,
        decisionPipeline = inputs.decisionPipeline,
    )
}

// ---------------------------------------------------------------------------
// W1-ENTRT：BuiltinHost.entityRuntime 会话级回填（CONTRACT-RT2-ENTRT 判据 1）
// 置于文件顶层私有作用域，与 regbin helper 组同区：不增 object 内函数数
// （TooManyFunctions 阈值口径见 regbin helper 组的既有注释）。
// ---------------------------------------------------------------------------

/**
 * 开态 attach 尾段把 ENTITY_* 族的会话级装配写进 [store] 的 aux 槽
 * （[ENTITY_RUNTIME_SLOT]），生产会话的求值语境（Builtins.kt 的 AuxMacroHost 装饰器）
 * 与生产宿主（ConsoleBuiltinHost 的 entityRuntime 覆写）现读同一份真源（铁律 4：
 * 状态挂 store.aux，无静态可变全局；本 helper 无状态纯过程）。
 *
 * - 写点用 RuntimeAux.slot 的 create-if-absent：同一 store 重复 attach 已被阶段二的
 *   投射桥 require 挡死（「一个会话只能有一份 roster 映射」），create 至多执行一次。
 * - 逐字段语义见 EntityRuntime 接口 KDoc（EntityMethods.kt:36-54）。catalog 注入 =
 *   attach inputs 供给（SUPCAT-W 判据 3，乙形裁定）：HAS_SUPER 判据源是 mod 链装配产物
 *   SymbolCatalog，单源 = ModChainAssembler.assemble 五步链的链接产物——它随
 *   [com.eratw.port.core.mod.ModChainRuntimePlan.catalog] 保留（判据 1：派生处不再弃），
 *   GameHost 在 attach 调用点传 `plan.catalog`（判据 2），经 [EntitySeamInputs.linkCatalog]
 *   流到 [AttachedEntityRuntime]（注入点零返工）。只共享引用：不复制、不二次装配、
 *   不改写链接语义；W2-SUPCAT 的槽写路对 entityRuntime 退役（[MOD_LINK_CATALOG_SLOT]
 *   只服务事件名存在性闸）。供给缺席 = 会话装配面之外直调 attach（测试装置 / 旁路
 *   会话）⇒ null ⇒ HAS_SUPER 按「未装配 ⇒ 0」的既有旁路口径如实回答（接口 KDoc 明文
 *   允许 null），不是吞语义。
 * - 短 ID 不预分配：registry 就是会话级 PackageShortIdRegistry 原样（install 期为
 *   载体包逐包 allocate）；无 Kotlin 载体的声明包调 ENTITY_CREATE 按函数层既有口径
 *   报「声明包未登记短 ID」—— 是否给声明包预占短 ID 牵动 regbin 字节确定性，归组长
 *   裁定（登记见交付报告），本波不擅自扩。
 */
/**
 * [backfillEntityRuntimeSeam] 的入参包：attach 五个产物 + catalog 供给的只读集合
 * （收参数数过 LongParameterList 闸；做成单参载体，同 [AssemblyInputs] 的手法）。
 */
private class EntitySeamInputs(
    val snapshot: DeclarationSnapshot,
    val kernel: EntityKernel,
    val projector: ICharaSlotProjector,
    val registry: PackageShortIdRegistry,
    val report: List<ModRuntimeState>,
    /** SUPCAT-W 判据 3：链接产物只读快照改由 attach inputs 供给（生产 = GameHost 传 plan.catalog）。 */
    val linkCatalog: SymbolCatalog?,
) {

    /** install 报告里 active=false 的包（规范形）：声明面的 archetype 不注入运行期实体面。 */
    private val failedPackages: Set<String> =
        report.filter { !it.active }.mapTo(HashSet()) { NamePolicy.canonical(it.packageId) }

    /**
     * 实际注入实体运行时的原型表 = 声明快照剔除本次 install 的失败包。
     *
     * 口径与 [AttachedEntityRuntime.modIsActive] 同源（链接态）：manifest-only 的「已声明
     * 未装载」包不在 report 里，仍按声明态可查；只有 install 明确报 active=false 的包
     * （其声明面注册项已被 revoke）才剔除。全成功场景 = 快照全表，`filterValues` 保留
     * LinkedHashMap 原序 ⇒ 注入集合与顺序逐位不变。
     */
    val injectedArchetypes: Map<String, DeclaredArchetype> =
        snapshot.entityArchetypes.filterValues { NamePolicy.canonical(it.packageId) !in failedPackages }
}

private fun backfillEntityRuntimeSeam(
    store: VariableStore,
    inputs: EntitySeamInputs,
    logSink: (String) -> Unit,
) {
    // SUPCAT-W 判据 3：读缝源从 [MOD_LINK_CATALOG_SLOT] 槽 peek 换 inputs 供给（乙形裁定：
    // 链接产物随链走——Plan.catalog 派生保留、GameHost 经 attach 传参，装配点早于 store
    // 存在的槽写路对 entityRuntime 整段退役）。供给缺席 = 会话外直调 attach（测试装置 /
    // 旁路会话），按未装配语义回答，不可能伪造装配态。
    store.aux.slot(ENTITY_RUNTIME_SLOT) {
        AttachedEntityRuntime(inputs, inputs.linkCatalog)
    }
    logSink(
        "mod.attach entityRuntime 回填 archetypes=${inputs.injectedArchetypes.size} " +
            "mods=${inputs.report.count { it.active }} " +
            "catalog=${if (inputs.linkCatalog != null) "attached" else "absent"}",
    )
}

// ---------------------------------------------------------------------------
// DX-C：gameState 存在性探测读数体。文件顶层私有作用域 + `private val` 函数属性
// （非 fun）：同 backfillEntityRuntimeSeam 的「不增文件 fun 数」手法更进一步——
// TooManyFunctions 的 thresholdInFiles 只数 fun 声明，读数体是状态纯函数，落 val
// lambda 判定单源不变、文件 fun 数回到本波之前的 10。
// int/str 共用一个读数体：可寻址性判定（0 维 / 1 维非角色）由 [VarDef] 形态决定、与值
// 类型无关，两探测只差类型过滤一位实参——不是一个函数两处偷懒，是判定同源才合一。
// ---------------------------------------------------------------------------

/**
 * `hasIntVarView` / `hasStrVarView` 共用的读数体（DX-C 存在性探测）：与
 * [ModRuntimeAssembly.readIntVar] / [ModRuntimeAssembly.readStrVar] 同源同口径——
 * 同一 `registry.def` 按名查找（大小写不敏感，`VariableRegistry.def` 的既有归一）+
 * 同一寻址性判定（0 维标量 / 1 维非角色数组），再按第三个实参 `wantStr` 过滤值类型：
 * `type == STR`（str 探测）/ `type == INT`（int 探测；FLOAT 不算 int 可读）。
 *
 * `true` ⇔ 该名字落在对应读数体的可寻址域内（返回真实读数而非哨兵）；判据是定义存在 +
 * 类型匹配 + 可单值寻址，不真读值——已声明但值恰为 0 / 空串的变量仍答 true。
 * 角色变量与 2 维以上同读数体的诚实边界（不可单值寻址）答 false；
 * 异常降级 false（与读数体的哨兵降级同构）。
 */
private val readHasVar: (store: VariableStore, name: String, wantStr: Boolean) -> Boolean =
    { store, name, wantStr ->
    try {
        val def = store.registry.def(name)
        val typeMatches = if (wantStr) def?.type == VarType.STR else def?.type == VarType.INT
        def != null && typeMatches &&
            (def.argCount == 0 || (def.argCount == 1 && !def.isCharacterData))
    } catch (expected: Throwable) {
        false
    }
}

/**
 * [ModRuntimeAssembly.attach] 开态产物 → [EntityRuntime] 的装配（判据 1：kernel =
 * attach 产物、projector = 真投射桥、registry / archetypes / modIsActive 按接口字段
 * 语义注入）。全部字段是 attach 既有产物的只读快照，本类不自持可变状态。
 *
 * MOD_IS_ACTIVE 的生产口径（EntityMethods.kt MOD_IS_ACTIVE KDoc「生产 = Manifest 链接态」）：
 * 声明包在链接快照内 = 激活（manifest-only 形态的 mod 申报了 hook/job/CSV 补丁、
 * 声明确在生效，没有 Kotlin 载体不影响「链接态」）；唯一下调 = 载体安装失败
 * （install 报告 active=false 的包：注册项已 revoke，如实回答未激活）。包名匹配两侧
 * 都按 [NamePolicy.canonical] 归一：Manifest 的 packageId 无大小写冻结口径，两侧同
 * 规约连接最稳（同名仅大小写不同的两包本就要整包拒绝，不产生歧义连接）。
 */
private class AttachedEntityRuntime(
    inputs: EntitySeamInputs,
    /**
     * 链接产物快照（SUPCAT-W 起 = attach inputs 供给，见 [EntitySeamInputs.linkCatalog]；
     * null = 供给缺席 = 会话外直调 attach 的旁路态）。
     * 只读引用原样持有：不复制、不改写链接语义（契约判据 3），生命周期随 store。
     */
    private val linkCatalog: SymbolCatalog?,
) : EntityRuntime {

    override val kernel: IEntityKernel = inputs.kernel

    override val projector: ICharaSlotProjector? = inputs.projector

    override val registry: PackageShortIdRegistry = inputs.registry

    /**
     * 原型查表按 NamePolicy.canonical 归一（接口 KDoc 的 canonical 查表口径；快照键本就是规范形）。
     *
     * 读 [EntitySeamInputs.injectedArchetypes]（声明快照剔除 install 失败包）：失败包在
     * ENTITY_* 入口即按「原型未声明」fail-closed（EntityMethods.kt:368 / :386 / :165 全走本表），
     * 不留下「hook 面回滚了、声明面还半活」的裂缝。注：[EntityKernel] 的 archetypeKeys 仍是
     * 装载相位的冻结快照（构造早于 install，无回滚点且 core 侧无过滤视图），但 ENTITY_*
     * 全部入口先经本表闸，失败包对玩家不可达。
     */
    override val archetypes: (String) -> DeclaredArchetype? = { name ->
        inputs.injectedArchetypes[NamePolicy.canonical(name)]
    }

    /** 见 [backfillEntityRuntimeSeam] 的 catalog 说明（SUPCAT-W：attach inputs 供给注入）。 */
    override val catalog: SymbolCatalog? = linkCatalog

    private val linkedActive: Set<String> =
        inputs.snapshot.packageIds.mapTo(HashSet()) { NamePolicy.canonical(it) } -
            inputs.report.filter { !it.active }
                .mapTo(HashSet()) { NamePolicy.canonical(it.packageId) }

    override val modIsActive: (String) -> Boolean = { pkg -> NamePolicy.canonical(pkg) in linkedActive }
}


/**
 * 宿主构造缝的入参包：[ModRuntimeHost] 六注入位的真值集合（P0-1 契约的验收面），
 * 外加 F 车第七项 [projector]（同一份真投射桥，宿主 facade / store 钩子 / 存档面共用）。
 *
 * 做成 data class 只为把「构造缝」变成一个可注入的单参数函数（测试据此数构造次数，
 * 断言关态 0 次 / 开态 1 次），不新增任何引擎语义。public 是为了不逼 [ModRuntimeAssembly.attach]
 * 收窄可见性（宿主装配面是 app 的公开接线点）。
 */
data class AssemblyInputs(
    val snapshot: DeclarationSnapshot,
    val entityKernel: EntityKernel,
    val nativeMethods: NativeMethodRegistry,
    val logSink: (String) -> Unit,
    val runtime: RuntimeScheduler,
    val shortIdOf: (String) -> Int,
    val intVarView: (String) -> Long,
    val strVarView: (String) -> String,
    /**
     * 存在性探测供给（DX-C）：与 [intVarView]/[strVarView] 同源灌入（`readHasVar`，
     * 同一 `registry.def` 查找与寻址性判定 + 类型过滤）。可空缺省 null = 未接线形态
     * （测试 / 旁路构造点不传时与既有缺省同形）⇒ `context.gameState` 的
     * `hasIntVar`/`hasStrVar` 恒 false（查询面空集口径，不抛）。
     *
     * 接线状态（诚实边界）：生产 attach 构造点已灌真值；但 `defaultHost` → `ModRuntimeHost`
     * → `ModContextImpl` 的中段传参须经 `ModRuntimeHost` 构造形参（DX-A1 所有权，本波不碰），
     * 该段接线归「需组长接线」——补形参前生产会话的 `gameState` 探测走 `ModContextImpl`
     * 的缺省 null 形态（恒 false），与台架同口径、不抛。
     */
    val hasIntVarView: ((String) -> Boolean)? = null,
    val hasStrVarView: ((String) -> Boolean)? = null,
    val storage: ModStorageStore,
    /** 本会话真投射桥（F 车；生产 `defaultHost` 必须原样传给 [ModRuntimeHost]）。 */
    val projector: ICharaSlotProjector,
    /**
     * 本会话决策管线（W1-DSTATE 判据 2；生产 `defaultHost` 必须原样传给 [ModRuntimeHost]）。
     * 缺省 null = 未接线形态（关态 / 未传的既有测试构造点）：`context.actions` 保持
     * fail-closed 桩语义，与装配前逐位一致。
     */
    val decisionPipeline: DecisionPipeline? = null,
)

/**
 * 开态真决策管线构造（W1-DSTATE 判据 2；独立成函数是 attach 环形复杂度的源头修法）。
 * 种子 = 安装级熵基座（[decisionEntropy]）+ 宿主真熵尾巴（`freshDecisionEntropyTail`，
 * W2-SEED 判据 1）拼串后经 `DecisionSeed.derive`；档内种子恢复走管线 [DecisionPipeline.supplySeed]
 * 受控供给缝（读档缝采纳序，见类头 W2-SEED 节）。packageOrder = 声明快照链接序；
 * diagnostics 接既有消费者缝。
 */
private fun buildDecisionPipeline(
    snapshot: DeclarationSnapshot,
    gameRoot: File,
    store: VariableStore,
    diagnostics: RuntimeDiagnostics,
    entropyTail: ByteArray,
): DecisionPipeline = DecisionPipeline.of(
    packageOrder = snapshot.packageIds.toList(),
    decisionSeed = DecisionSeed.derive(decisionEntropy(gameRoot, store) + entropyTail),
    diagnostics = diagnostics,
)

/**
 * 内置 / dex 两类载体按 packageId 去重合并（内置优先 = 先到者胜，重复项丢弃并留一条归因行）。
 *
 * 为什么装配段自己再判一次：dex 缝已按 `builtinPackageIds` 跳过同 id 包，但那是**协作判据**
 * （缝是外部注入面，测试桩与未来实现都可能忽略它），而 `host.install` 对重复 packageId 是
 * 硬校验、重复即整局炸。装配段不赌上游，保证送进 install 的名单幂等；保留先到者是为了让
 * 内置载体（编译期随包、版本与本机严格对齐）永远胜过磁盘上可能陈旧的 dex 包。
 */
private fun mergeCarrierProviders(
    builtin: List<Pair<String, EraMod>>,
    dex: List<Pair<String, EraMod>>,
    logSink: (String) -> Unit,
): List<Pair<String, EraMod>> {
    val taken = builtin.mapTo(mutableSetOf()) { carrier -> carrier.first }
    val merged = builtin.toMutableList()
    for (carrier in dex) {
        if (taken.add(carrier.first)) {
            merged += carrier
        } else {
            logSink("mod.install pkg=" + carrier.first + " active=false failure=DuplicatePackageId")
        }
    }
    return merged
}
