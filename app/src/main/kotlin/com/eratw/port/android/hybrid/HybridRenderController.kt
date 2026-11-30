package com.eratw.port.android.hybrid

import com.eratw.port.core.screen.ScreenKey
import com.eratw.port.core.screen.ScreenKeyBuilder
import com.eratw.port.core.screen.ScreenRow
import com.eratw.port.core.screen.ScreenRowControl
import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.frame.ExtractionStats
import com.eratw.port.render.frame.FragmentDeliveryReport
import com.eratw.port.render.frame.FragmentExtractor
import com.eratw.port.render.frame.FragmentFrame
import com.eratw.port.render.frame.FragmentFrameSpec
import com.eratw.port.render.frame.FragmentHitGate
import com.eratw.port.render.frame.FragmentId
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.FragmentSurface
import com.eratw.port.render.frame.FragmentSurfaceRegistry
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.HitResolution
import com.eratw.port.render.frame.LayerClaim
import com.eratw.port.render.frame.LayerKind
import com.eratw.port.render.frame.ResolvedFragmentClaim
import com.eratw.port.render.view.ConsoleScreen

/**
 * 接管一个包的全部片段槽位（HYBRID-UI-1 W2 共享协议；:app 侧实现与本接口同源）。
 *
 * 两个方法都是**被帧泵单拍驱动**的纯同步调用，实现方不许自己起线程、定时器或 Choreographer。
 * 本接口**没有**任何跨调用的帧缓冲（HYBRID-REFACTOR-1 P0-3）：一帧里先 [buildClaims] 声明
 * 要哪几个片段，注册表再按片段逐个调 [renderSlots]，每一片各交自己这一块的槽位。谁被成功
 * 交付只由注册表记账，实现方不保留「上一帧剩下的槽位」，因此也没有需要事后按声明集合过滤的
 * 残帧 —— 旧的三方法（beginFrame / present 写内部缓冲 / drainSlots）已删除。
 */
interface HybridSlotSurface {

    /**
     * 本帧要接管的片段声明（每帧重算：片段集合与矩形随屏变化）。
     *
     * @param screenKey 本帧屏指纹（同一屏内稳定）。
     * @param fragments 本帧提取出的全部片段（已按屏结构切好）。
     * @return 声明列表；空 = 本帧不接管任何片段。
     */
    fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim>

    /**
     * 把一个片段渲染成零到多个槽位。
     *
     * 只为本片段生成槽位，不许读取、追加或依赖同帧其它片段的产出（无副作用、可重入、可只调
     * 其中一片）。行号口径：片段矩形是**视口行**，返回值一律用**快照行**（视口行 + [FragmentFrame.visibleRowBase]）。
     *
     * @param frame 该片段的交付帧（活屏、屏指纹、可见行基址、单调时钟）。
     * @return 本片段这一帧的槽位；空表 = 本片段这帧不铺任何东西。
     */
    fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot>
}

/**
 * 混合覆盖层的生产枢纽（HYBRID-UI-1 W2 / R1–R3，HYBRID-REFACTOR-1 P0-3 收口）：把「一帧控制台」
 * 变成「一组槽位 + 一个命中闸」。
 *
 * 设计要点（硬约束，改之前先看波次契约）：
 * 1. **脏检测在控制器里，不在壳层里**：只认度量快照值相等 + 发布代数 + 可见行基址 + 函数键
 *    四项；静止帧零提取、零分配、零 present，壳层不必自己记忆任何东西。
 * 2. **关态彻底短路**：[setEnabled] 传 false 时同步关掉注册表、清空命中闸与脏键并立刻返回 OFF；
 *    [syncFrame] 关态连屏指纹都不构造。壳层因此可以无脑每帧调一次。
 * 3. **命中只有一条闸**：[interceptHit] 是本类唯一对外命中判定，壳层只把它交给
 *    CanvasConsoleView.fragmentHitInterceptor 这一个入口，不许在别处补判定。
 * 4. **死手开关白拿**：present 抛异常的片段由注册表按（包 + 片段）摘除，下一帧不再调用它，
 *    也不影响同包其它片段与命中闸的其余部分。
 * 5. **整个混合阶段独立异常隔离**：[syncFrame] 自己兜住提取 / 声明 / 交付 / 槽位组装里抛出的
 *    Exception，只累计失败计数并降级 [HybridOverlayState.OFF]（清命中闸），**绝不外抛** ——
 *    外层主帧泵的 UiFaultBreaker 是按游戏主帧计的，覆盖层坏了不许把游戏一起停掉。
 * 6. **BASE 层非贴底自动挂起**：玩家向上回看历史时不给 BASE 槽位（不铺整视口不透明底色），
 *    否则原版历史正文会被整块盖死；滚回底部下一帧自动恢复（原版 ScrollBar.Value == Maximum 口径）。
 *
 * 线程口径：只在 UI 线程（主帧泵）调用；内部不做同步，也没有自己的线程。
 *
 * @param registry 片段注册表（生产用缺省实例；单测可注入同一实例观察交付次数）
 * @param frameBudget 单帧耗时账本（HYBRID-UI-W3B §7-7，缺省 16ms 预算 / 240 帧窗口）
 */
class HybridRenderController(
    val registry: FragmentSurfaceRegistry = FragmentSurfaceRegistry(),
    val frameBudget: HybridFrameBudgetTracker = HybridFrameBudgetTracker(),
) {

    private val surfaces = LinkedHashMap<String, SurfaceAdapter>()

    private var cachedState: HybridOverlayState = HybridOverlayState.OFF
    private var gate: FragmentHitGate? = null
    private var delivery: FragmentDeliveryReport? = null

    private var frameRevision: Long = Long.MIN_VALUE
    private var frameRowBase: Int = Int.MIN_VALUE
    private var frameFunctionKey: String? = null
    private var frameMetrics: ConsoleGridMetrics? = null
    private var epoch: Long = 0L
    private var frameFailures: Int = 0
    private var lastFailureName: String? = null
    private var lastStats: ExtractionStats? = null

    /** 最近一次算出的覆盖层状态（关态或降级后恒为 HybridOverlayState.OFF）。 */
    val state: HybridOverlayState
        get() = cachedState

    /** [state] 的函数式等价物（与契约里的方法名一致）。 */
    fun currentState(): HybridOverlayState = cachedState

    /** 最近一次交付报告（诊断与单测用）：关态或从未开过时为 null。 */
    fun lastDeliveryReport(): FragmentDeliveryReport? = delivery

    /** 已在 [surfaces] 里登记的包数（诊断用）。 */
    fun surfaceCount(): Int = surfaces.size

    /** 混合阶段内部异常累计次数（诊断与单测用；这些异常不会抛给帧泵，也不会拖停主帧）。 */
    fun failureCount(): Int = frameFailures

    /** 最近一次内部异常的异常类名（诊断用，便于汇报里写明是哪一类炸的）。 */
    fun lastFailureName(): String? = lastFailureName

    /**
     * 最近一帧的提取覆盖率读数（HYBRID-UI-W3B 阶段 2 的可观测入口）：总行数、识别行数、
     * 未识别行数与图元行数。关态或清空后为 null；与片段表来自同一次提取。
     */
    fun lastExtractionStats(): ExtractionStats? = lastStats

    /**
     * 单帧耗时账本的只读快照（HYBRID-UI-W3B §7-7）：总帧数、超 16ms 帧数、最近窗口 p95 与最大值。
     *
     * 关态不记账（[syncFrame] 在短路处就返回了），所以这里的读数只覆盖「覆盖层真正开着的帧」。
     * 返回不可变快照，可在任意线程读；本方法本身不做同步也不分配环形缓冲。
     */
    fun frameBudgetSnapshot(): FrameBudgetSnapshot = frameBudget.snapshot()

    /**
     * 登记一个接管方（通常一包一个）。
     *
     * 注册表没有单独的 register 方法：它按「包 + 声明」整体覆盖式 claim，所以这里先用**空声明**
     * 占位（claimCount 立刻可见），等下一帧 [syncFrame] 用真实声明覆盖。重复登记同 packageId
     * 视为换实现。
     *
     * @param packageId 包标识（冲突与死手开关的匹配键）
     * @param surface 接管方实现（无副作用 renderSlots 那一版）
     */
    fun registerSurface(packageId: String, surface: HybridSlotSurface) {
        val adapter = SurfaceAdapter(surface)
        surfaces[packageId] = adapter
        registry.claim(packageId, adapter, emptyList())
    }

    /**
     * 热切总开关（设置页改完回前台立刻生效的那条路）。
     *
     * 开：同步注册表 enabled，返回上次缓存状态（下一帧 [syncFrame] 重算，避免在 onResume
     * 里做提取）。关：同步注册表、清空脏键与命中闸、状态立即归 OFF，这一秒起零提取、零分配、
     * 零覆盖层节点，命中拦截立刻放行。
     *
     * @param enabled 新的开关值
     * @return 切换后的状态
     */
    fun setEnabled(enabled: Boolean): HybridOverlayState {
        registry.enabled = enabled
        if (enabled) return cachedState
        // 清空四项脏键：下一次 [syncFrame] 必然重算（热切回来第一帧就要有槽位）。
        frameRevision = Long.MIN_VALUE
        frameRowBase = Int.MIN_VALUE
        frameFunctionKey = null
        frameMetrics = null
        gate = null
        delivery = null
        lastStats = null
        cachedState = HybridOverlayState.OFF
        return cachedState
    }

    /**
     * 主帧泵单拍：把一帧控制台同步成覆盖层状态。
     *
     * 关态 / 没有活屏 / 没有度量快照时清掉命中闸并返回 OFF（不构造屏指纹、不提取、不交付）。
     * 四项脏键都没变时直接返回缓存状态（静止帧零重算）。任何 Exception 都在本方法内消化成
     * 「这一帧没有覆盖层」：计数 +1、清闸、返回 OFF，不向调用方抛。
     *
     * @param screen 本帧活屏（CanvasConsoleView.activeConsoleScreen()）
     * @param functionKey 当前页面函数键（GameHost.currentScreenFunctionKey()）
     * @param frameRevision 控制台发布代数（GameHost.consoleFrameRevision()）
     * @param metrics 本帧坐标桥快照（CanvasConsoleView.gridMetricsSnapshot()）
     * @return 本帧覆盖层状态（不可变，可直接塞进 Compose 状态）
     */
    fun syncFrame(
        screen: ConsoleScreen?,
        functionKey: String?,
        frameRevision: Long,
        metrics: ConsoleGridMetrics?,
    ): HybridOverlayState {
        if (!registry.enabled || screen == null || metrics == null) {
            gate = null
            lastStats = null
            return HybridOverlayState.OFF
        }
        val startedAtNanos = System.nanoTime()
        val next = runCatching {
            if (frameChanged(functionKey, frameRevision, screen.visibleRowBase, metrics)) {
                recomputeFrame(screen, functionKey, frameRevision, metrics)
            } else {
                cachedState
            }
        }.getOrElse { t ->
            // 契约要求覆盖层任何异常都不许外抛拖死主帧泵；但 Error（含 OOM）仍走崩溃处理器，
            // 不许在这里被顺手吞掉。
            if (t !is Exception) throw t
            degradeToOff(t)
        }
        // 开态的每一帧都记账：脏帧重算与静止帧缓存返回都是真实的主帧成本，只记前者会让
        // p95 看不见「每帧都走一遍脏键比较」的底噪。关态在上面短路，不进本账本。
        frameBudget.record(System.nanoTime() - startedAtNanos)
        return next
    }

    /**
     * 失败降级：计数 +1、清命中闸、状态归 OFF 并返回它。
     *
     * 脏键**保留本帧的值**（[recomputeFrame] 进门就先记账），所以同一个坏帧不会因为状态是 OFF 就
     * 在 60fps 上反复重算 —— 下一次重试发生在屏内容真正变化（发布代数 / 函数键 / 基址 / 度量变）时。
     *
     * @param t 本帧吞掉的内部异常（只记类名，不留引用）
     */
    private fun degradeToOff(t: Exception): HybridOverlayState {
        frameFailures += 1
        lastFailureName = t.javaClass.simpleName
        gate = null
        lastStats = null
        cachedState = HybridOverlayState.OFF
        return cachedState
    }

    /** 脏键已变时重算一帧：指纹 → 提取 → 声明 → 交付 → 槽位 → 命中闸。 */
    private fun recomputeFrame(
        screen: ConsoleScreen,
        functionKey: String?,
        frameRevision: Long,
        metrics: ConsoleGridMetrics,
    ): HybridOverlayState {
        // 脏键先记账再算：本帧若抛异常（下面任何一步），下一帧不会在同一坏帧上反复重试。
        this.frameRevision = frameRevision
        frameRowBase = screen.visibleRowBase
        frameFunctionKey = functionKey
        frameMetrics = metrics

        // P1-3：同一脏帧的正文只取一次，指纹与提取共享同一份快照 —— 两次取文在帧间滚动时
        // 可能拿到前后两屏，指纹与片段就会各说各话。
        val texts = screen.snapshotText()
        val screenKey = buildScreenKey(screen, functionKey, texts)
        // 同一份 texts 只喂一次提取：覆盖率读数与片段表必须来自同一帧快照，否则 stats 会与
        // 实际铺出来的槽位各说各话（一帧只取一次快照的口径同样覆盖 stats）。
        val extraction = FragmentExtractor.extractWithStats(screen, screenKey, texts)
        lastStats = extraction.stats
        val fragments = extraction.fragments
        epoch += 1
        for ((packageId, adapter) in surfaces) {
            adapter.beginFrame()
            registry.updateClaims(packageId, adapter, claimsOf(adapter.surface, screenKey, fragments))
        }
        val report = registry.deliverAll(
            epoch = epoch,
            screenKey = screenKey,
            fragments = fragments,
            screen = screen,
            frame = FragmentFrameSpec(visibleRowBase = frameRowBase),
        )
        delivery = report
        val active = activeClaims(report, screen.viewport.atBottom)
        val slots = mutableListOf<HybridFragmentSlot>()
        for (entry in active) {
            val adapter = surfaces[entry.claim.packageId] ?: continue
            for (staged in adapter.staged[entry.claim.fragmentId].orEmpty()) {
                slots += normalizeBase(staged, metrics)
            }
        }
        gate = registry.hitGate(active, frameRowBase)
        val next = HybridOverlayState(enabled = true, metrics = metrics, slots = slots.toList())
        cachedState = next
        return next
    }

    /**
     * 一个包的声明；声明可能来自第三方包，抛异常只等于「本包这帧不接管」。
     *
     * 异常不进 [cachedState] 也不改其它包的声明与交付 —— 本帧本包的片段没有声明、没有槽位，
     * 原版像素照常上屏（片段级降级）。
     *
     * @param surface 本包的接管面
     * @param screenKey 本帧屏指纹
     * @param fragments 本帧片段集合
     * @return 声明列表；本包抛异常时返回空表
     */
    private fun claimsOf(
        surface: HybridSlotSurface,
        screenKey: ScreenKey,
        fragments: List<FragmentSnapshot>,
    ): List<LayerClaim> = runCatching {
        surface.buildClaims(screenKey, fragments)
    }.getOrElse { t ->
        if (t !is Exception) throw t
        frameFailures += 1
        lastFailureName = t.javaClass.simpleName
        emptyList()
    }

    /**
     * 本帧生效的声明：交付成功（report.resolved）且允许上屏的那些。
     *
     * BASE 层特殊（HYBRID-REFACTOR-1 P1-2）：历史滚动非贴底时自动挂起。BASE 会被 [normalizeBase]
     * 铺满整个视口，而宿主对 BASE / PANEL 一律用不透明面板色打底，玩家正在回看的历史会被整块
     * 盖死。贴底判据与原版同源（ScrollBar.Value == Maximum），这里读 [ConsoleScreen.viewport] 的
     * atBottom。挂起只影响本帧槽位与命中闸：声明与交付照旧，滚回底部后下一帧自动恢复。
     *
     * @param report 本帧交付报告
     * @param atBottom 本帧是否贴底（历史没有被压到视口下方）
     * @return 允许进入槽位组装与命中闸的声明
     */
    private fun activeClaims(report: FragmentDeliveryReport, atBottom: Boolean): List<ResolvedFragmentClaim> =
        if (atBottom) {
            report.resolved
        } else {
            report.resolved.filter { it.claim.layer != LayerKind.BASE }
        }

    /**
     * 单点命中仲裁（壳层唯一入口）。
     *
     * @param snapshotRow 快照行（CanvasConsoleView.tap 给的就是这个口径，已含可见行基址）
     * @param col 半角格列
     * @return true = 覆盖层吞掉这一击（壳层不要把它递给引擎）；false = 放行
     */
    fun interceptHit(snapshotRow: Int, col: Int): Boolean {
        val active = if (registry.enabled) gate else null
        if (active == null) return false
        // 快照行直传：FragmentHitGate.resolve 内部只减一次 visibleRowBase（P0-2 的单一换算点），
        // 调用方一律给快照行。这里再减一次就是同一屏两套行号，滚动回看后整片命中错位。
        val resolution = active.resolve(snapshotRow, col)
        return resolution is HitResolution.Swallowed && resolution.claim.claim.hitPolicy == HitPolicy.SWALLOW
    }

    /**
     * BASE 层槽位的视口归一（W3-R3）。
     *
     * BASE 是「底图一块」：它的份量是**当前整个可见区**，不是它自己声明的那几行。片段提取器按行
     * 形状切出来的 BASE 矩形只覆盖正文那几行，滚动后行表还会少于视口行数（尾部留白），直接按原
     * 矩形铺底色就会在上下缘露出原版像素。所以这里统一改写成「基址行 .. 基址行 + 视口行数」×
     * 「0 .. 视口列数」——**用度量快照里的视口行数而不是屏幕总行数**，行表比视口短时右端也只到
     * 视口底，不会多铺一块空底。非 BASE 层原样返回（PANEL / DECOR 的矩形就是它的语义边界）。
     *
     * @param slot 本帧待上屏的槽位
     * @param metrics 本帧坐标桥快照
     * @return 归一后的槽位（BASE 层返回副本，其余返回原对象）
     */
    private fun normalizeBase(slot: HybridFragmentSlot, metrics: ConsoleGridMetrics): HybridFragmentSlot =
        if (slot.layer != LayerKind.BASE) {
            slot
        } else {
            slot.copy(
                rowStart = metrics.visibleRowBase,
                rowEnd = metrics.visibleRowBase + metrics.viewportRows,
                colStart = 0,
                colEnd = metrics.viewportCols,
            )
        }

    /** 四项脏键是否有变化。 */
    private fun frameChanged(
        functionKey: String?,
        frameRevision: Long,
        rowBase: Int,
        metrics: ConsoleGridMetrics,
    ): Boolean = this.frameRevision != frameRevision ||
        frameRowBase != rowBase ||
        frameFunctionKey != functionKey ||
        frameMetrics != metrics

    /**
     * 用**可见行正文 + 对齐后的控件**构造屏指纹。
     *
     * 必须带控件：提取器在行数一致时直接复用指纹里的行形状，不带控件的话步进条与按钮行会退化
     * 成正文，覆盖层就认不出该把哪几行交出去。控件按 hit 行基址对齐到可见行（与提取器同一
     * 口径：偏移 = hitRowBase - visibleRowBase）。
     *
     * P1-3：正文由调用方一次取好传进来（[recomputeFrame] 的本帧快照），本方法不再回屏取文；
     * 提取器走三参重载吃同一份 texts，一帧只调一次 [ConsoleScreen.snapshotText]。
     *
     * @param screen 本帧屏
     * @param functionKey 本帧函数键（可为空）
     * @param texts 本帧可见行快照（与提取器共享）
     */
    private fun buildScreenKey(screen: ConsoleScreen, functionKey: String?, texts: List<String>): ScreenKey {
        val offset = screen.hitRowBase - screen.visibleRowBase
        val controlsByRow = LinkedHashMap<Int, MutableList<ScreenRowControl>>()
        for (target in screen.buttons.all()) {
            val row = target.row + offset
            if (row < 0 || row >= texts.size) continue
            controlsByRow.getOrPut(row) { mutableListOf() } += ScreenRowControl(
                label = target.label.orEmpty(),
                submitValue = target.value.toString(),
                colStart = target.colStart,
                colEnd = target.colEnd,
            )
        }
        val rows = texts.mapIndexed { index, text ->
            ScreenRow(text, controlsByRow[index] ?: emptyList())
        }
        return ScreenKeyBuilder.build(functionKey.orEmpty(), rows)
    }

    companion object {
        /**
         * 构造生产默认控制器：内置接管面集中在这一处装配，壳层只调本工厂，不散落注册代码。
         *
         * @param registry 可注入注册表（测试用）；缺省为新建的关态注册表。
         */
        fun createDefault(
            registry: FragmentSurfaceRegistry = FragmentSurfaceRegistry(),
        ): HybridRenderController = HybridRenderController(registry).apply {
            registerSurface(CustomTerminalSurface.PACKAGE_ID, CustomTerminalSurface())
            registerSurface(ShopMainSurface.PACKAGE_ID, ShopMainSurface())
            registerSurface(TrainCommandSurface.PACKAGE_ID, TrainCommandSurface())
            registerSurface(StatusScreenSurface.PACKAGE_ID, StatusScreenSurface())
            registerSurface(CharaListSurface.PACKAGE_ID, CharaListSurface())
            registerSurface(SaveLoadSurface.PACKAGE_ID, SaveLoadSurface())
        }
    }
}

/**
 * 把无副作用接管面挂到纯 JVM 注册表上的适配器（HYBRID-REFACTOR-1 P0-3 的关键一环）。
 *
 * 注册表按片段调 [present]；这里只把**这一个片段**的产出暂存到本帧的局部表（键 = 片段身份），
 * 帧末由控制器只取 report.resolved 里的生效片段并进槽位。present 抛异常、被超时摘除、或在同
 * 片段仲裁里输掉的片段，产出都没有机会进入本帧槽位 —— 不需要旧实现那种「事后按声明集合过滤」
 * 的 fail-open 兜底。暂存表每帧开始由 [beginFrame] 清空，不跨帧累积。
 *
 * @param surface 无副作用的接管面实现
 */
private class SurfaceAdapter(val surface: HybridSlotSurface) : FragmentSurface {

    /** 本帧逐片段产出（键 = 片段身份）；[beginFrame] 清空，帧末由控制器按 resolved 取用。 */
    val staged: HashMap<FragmentId, List<HybridFragmentSlot>> = HashMap()

    /** 清空上一帧的暂存（每帧在声明之前调一次）。 */
    fun beginFrame() {
        staged.clear()
    }

    override fun present(frame: FragmentFrame) {
        val produced = surface.renderSlots(frame)
        if (produced.isNotEmpty()) staged[frame.fragment.id] = produced
    }
}
