package com.eratw.port.android

import com.eratw.port.modapi.EntityId
import com.eratw.port.modapi.HeirSelectionBridge

/**
 * 设置页「家督继任」的玩家面数据桥（task-160 / Lane HB；ADR-015 S3 手动继任的玩家入口）。
 *
 * ## 为什么是「请求队列 + 页边界 drain + 快照回写」
 *
 * 作者面 [HeirSelectionBridge] 只能在会话的 VM 线程上调：实现方读自己的装配引用，而这些引用在
 * 装载完成前是 lateinit（提前调用抛 UninitializedPropertyAccessException），它还读 settings /
 * storage 这类只在本局内有效的视图。设置页是另一个 Activity、另一个线程，也不可能持有
 * ModRuntimeSession（禁单例、禁 Activity 直摸会话对象）。于是两侧只交换纯数据：
 *
 * 1. 设置页点选 / 清除 → [ModHeirRequests] 入队（按包去重，后到覆盖）；
 * 2. 游戏侧页边界（GameHost 的 drain）→ 经 ModCapabilityProbe 按能力探测载体 → 调桥 → 结果经
 *    [ModHeirFeed] 回写成 [ModHeirSnapshot]；
 * 3. 设置页下次渲染读快照；本局没有任何载体支持继任能力时整块不渲染。
 *
 * 队列与快照都不持 host / session / mod 实例引用，收口时两侧 clear()，不跨局残留。
 *
 * ## 口径边界（W2-2D 起物理隔断）
 *
 * 本文件只碰 mod-api 的窄契约 [HeirSelectionBridge]，一个业务 mod 的包都不 import —— app 生产
 * 源集对业务实现 0 依赖由构建期依赖（:mod-registry 的 implementation）物理拦着。继任语义
 * （eldest / youngest / manual 各自的结算时机、手动指定失败条件）全留在实现方，这里不复制、
 * 不改写、不枚举规则；连「哪个模式名算手动」都由桥自己回答（isManualSuccession）。
 */

/** 一条待兑现的继任意图；[packageId] = 提供继任能力的那个载体的包名（不写死任何常量）。 */
sealed class ModHeirRequest {
    /** 目标包名（按包去重 / 过滤用；第二家实现继任面不需要改队列形态）。 */
    abstract val packageId: String

    /** 手动指定继任者（[heirRaw] = EntityId.raw）。 */
    data class Choose(override val packageId: String, val heirRaw: Long) : ModHeirRequest()

    /** 清除手动指定（交回当前继承规则）。 */
    data class Clear(override val packageId: String) : ModHeirRequest()
}

/**
 * 设置页 → 游戏侧的请求队列（一次性投递，不跨会话）。
 *
 * 语义与 ModReinstallRequests / ModSettingsNotifyChannel 同源：同包后到覆盖（去重）、首投递序
 * 出队、drain 取走即清、收口 clear。非法包名 / 非法 EntityId 入队**静默拒绝并返 false**
 * （入队失败不回流 UI，按钮下一帧按快照回到真值）。
 */
object ModHeirRequests {
    private val lock = Any()

    /** packageId 形状闸（与 ModEnablement.PACKAGE_ID_PATTERN 同口径的本地副本）。 */
    private val PACKAGE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /** 首投递序 = 插入序；同包再入队只更新值、不改变位次。 */
    private val pending = LinkedHashMap<String, ModHeirRequest>()

    /** 入队「指定继任者」；[heirRaw] 必须是合法实体 id（0 = EntityId.NULL，不接受）。 */
    fun requestChoose(packageId: String, heirRaw: Long): Boolean {
        if (!PACKAGE_ID.matches(packageId) || heirRaw == EntityId.NULL.raw) return false
        synchronized(lock) { pending[packageId] = ModHeirRequest.Choose(packageId, heirRaw) }
        return true
    }

    /** 入队「清除指定」。 */
    fun requestClear(packageId: String): Boolean {
        if (!PACKAGE_ID.matches(packageId)) return false
        synchronized(lock) { pending[packageId] = ModHeirRequest.Clear(packageId) }
        return true
    }

    /** 取走全部请求并清空（取走即清：没被取走的请求不会在下一拍被重投）。 */
    fun drain(): List<ModHeirRequest> {
        synchronized(lock) {
            if (pending.isEmpty()) return emptyList()
            val out = pending.values.toList()
            pending.clear()
            return out
        }
    }

    /** 收口清场（会话结束 / 未兑现请求随会话丢弃）。 */
    fun clear() {
        synchronized(lock) { pending.clear() }
    }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    /** 当前积压的该包请求（设置页用来在快照到来之前回显最后一次点击）。 */
    internal fun pendingFor(packageId: String): ModHeirRequest? =
        synchronized(lock) { pending[packageId] }
}

/** 继任模式「手动」的原文（快照默认值与 UI 文案映射共用；业务判定归实现方）。 */
private const val MODE_MANUAL: String = "manual"

/** 快照里的一条候选继任者；[raw] = EntityId.raw，[displayName] = 作者面 title 的只读投影
 * （空标题时为 null，UI 按约定只显示 #raw）。 */
data class ModHeirCandidate(val raw: Long, val displayName: String? = null)

/**
 * 会话 → 设置页的真值快照（纯数据，不持任何会话 / mod 引用）。
 *
 * - [packageId]：本次回写来自哪个载体（设置页据此入队，不写死包名）；
 * - [mode]：本局当前继承规则原文（manual / eldest / youngest；标签映射在 UI 侧）；
 * - [candidates]：作者面当前认可的候选（已滤掉悬空 / RETIRED，按 raw 升序）；
 * - [pendingRaw]：本局已指定的手动继任者（null = 未指定）；
 * - [manual]：作者面回答的「当前是否允许手动指定」。**生产一律由桥填**
 *   （HeirSelectionBridge.isManualSuccession）；默认值只为兼容既有四参构造（数据类相等性不变）。
 */
data class ModHeirSnapshot(
    val packageId: String,
    val mode: String,
    val candidates: List<ModHeirCandidate>,
    val pendingRaw: Long?,
    val manual: Boolean = mode == MODE_MANUAL,
)

/**
 * 最近一次页边界回写的快照槽 + 本局「支持继任能力的活跃包」名册；单引用读写，@Volatile 足够；
 * 不跨局，收口清空。
 *
 * 名册的存在理由：设置页不能扫盘猜「哪个已启用包有继任能力」（那是业务能力，盘上只有 manifest），
 * 也不能硬编码包名 ⇒ 由宿主在页边界按能力探测后回写，设置页只读它。空集 = 整块不渲染；
 * 有包但快照未到 = 显示「尚未就绪」（既有 UX）。
 */
object ModHeirFeed {
    @Volatile
    private var current: ModHeirSnapshot? = null

    @Volatile
    private var supported: Set<String> = emptySet()

    fun publish(snapshot: ModHeirSnapshot) {
        current = snapshot
    }

    fun read(): ModHeirSnapshot? = current

    /** 回写「本局支持继任能力的活跃包」（页边界探测结果；空集 = 本局没有该能力）。 */
    fun publishSupported(packages: Set<String>) {
        supported = packages
    }

    /** 本局支持继任能力的活跃包（设置页据此决定整块是否渲染）。 */
    fun supportedPackages(): Set<String> = supported

    fun clear() {
        current = null
        supported = emptySet()
    }
}

/**
 * 页边界翻译器：请求 → 桥调用 → 快照回写（VM 线程调用，唯一兑现点）。
 *
 * [packageId] 或 [bridge] == null（本局没有载体实现继任能力 / 停用 / 装载失败 / 已收口）或
 * 桥报不出模式原文 ⇒ 清空快照并返 false：设置页据此不显示候选，不出现「点了没反应的按钮」。
 * 逐条请求直接调桥，实现方的拒绝（非 manual 规则、非法候选）不抛异常、只影响下一帧快照里的
 * pendingRaw。
 */
object ModHeirBridge {
    fun apply(
        requests: List<ModHeirRequest>,
        packageId: String?,
        bridge: HeirSelectionBridge?,
    ): Boolean {
        if (packageId == null || bridge == null) {
            ModHeirFeed.clear()
            return false
        }
        val mode = bridge.successionMode() ?: run {
            ModHeirFeed.clear()
            return false
        }
        for (request in requests) {
            if (request.packageId != packageId) continue
            when (request) {
                is ModHeirRequest.Choose -> bridge.chooseSuccessor(EntityId(request.heirRaw))
                is ModHeirRequest.Clear -> bridge.clearSuccessor()
            }
        }
        // 候选与名字同一次页边界取好：设置页只吃快照，不在 Compose 里读会话数据。
        val candidates = bridge.candidates()
        val names = bridge.displayNames(candidates)
        ModHeirFeed.publish(
            ModHeirSnapshot(
                packageId = packageId,
                mode = mode,
                candidates = candidates.map { ModHeirCandidate(it.raw, names[it]) },
                pendingRaw = bridge.pendingSuccessor()?.raw,
                manual = bridge.isManualSuccession(),
            ),
        )
        return true
    }
}
