package com.eratw.port.android.hybrid

import com.eratw.port.core.screen.ScreenKey
import com.eratw.port.render.frame.FragmentFrame
import com.eratw.port.render.frame.FragmentId
import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerClaim
import com.eratw.port.render.frame.LayerKind

/** 内置功能屏切片的标准声明优先级：本包只声明本屏少量片段，压过通用名词类接管方即可。 */
internal const val SLICE_CLAIM_PRIORITY: Int = 10

/** 同层同精度平手时的标准顺序（各片段同序，靠片段身份区分）。 */
internal const val SLICE_CLAIM_ORDER: Int = 0

/** 标准匹配精度：函数键命中 + 片段身份双确认。 */
internal const val SLICE_MATCH_PRECISION: Int = 2

/** 装饰徽标最多占的列数：再宽就会盖住原版正文里的后半句。 */
internal const val SLICE_BADGE_MAX_COLS: Int = 12

/** 装饰徽标占的行数。 */
internal const val SLICE_BADGE_ROWS: Int = 1

/**
 * 内置功能屏切片的统一底座（HYBRID-UI-W3B 阶段 1）。
 *
 * 合并原先散在 CustomTerminalSurface 与 SliceSurfaceEngine 里的重复骨架：包标识、函数键别名、
 * 标准优先级/顺序/精度、声明框架、三层分工的槽位构造、行基址平移与稳定槽位 ID。子类只回答
 * 三个方言问题——本屏接管哪些片段种类（[layerOf]）、命中策略（[hitPolicyOf]）、哪些片段要
 * 主动避让（[shouldSkipFragment]）——其余行为一处收敛，避免每个新屏复制一份样板后又各自漂移。
 *
 * 三层分工（契约 §1 组 B 的既有语义，本类不改）：
 * - PANEL + SWALLOW：带控件的按钮组（消费触摸，点击提交原版按钮真值）；
 * - PANEL + FORWARD：状态带（画出可读读数，但不吞触摸，原版 tap 链照常走）；
 * - DECOR + FORWARD：标题行上的小徽标（透明层，不铺底色、不拦事件）。
 *
 * 坐标口径：片段矩形是**视口相对行**，槽位对外一律**快照行**，所以 [renderSlots] 自己加
 * [FragmentFrame.visibleRowBase]。接管面因此不知道、也不需要知道滚动状态，行基址的单一真值源
 * 始终在宿主（控制器）。
 *
 * 装饰计划（[decorTargetId]）是**声明期的派生读数**，不是跨帧的槽位缓冲：它只决定同一片段按
 * 哪一层交付，槽位本身每片段即时返回，不累积、不跨帧残留。
 *
 * @param packageId 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）
 * @param functionNames 本屏认的函数键别名集合（大小写不敏感，空白自动裁掉）
 */
abstract class HybridSliceSurfaceBase(
    val packageId: String,
    functionNames: Set<String>,
) : HybridSlotSurface {

    private val normalizedFunctionNames: Set<String> = functionNames
        .mapNotNull { name -> name.trim().uppercase().takeIf { it.isNotEmpty() } }
        .toSet()

    /** 本帧被挑作装饰徽标的片段身份；由 [buildClaims] 写入，[renderSlots] 只读。 */
    private var decorTargetId: FragmentId? = null

    /** 声明优先级（子类可覆写，缺省 = 内置切片的统一档位）。 */
    protected open val claimPriority: Int
        get() = SLICE_CLAIM_PRIORITY

    /** 声明顺序（缺省同上）。 */
    protected open val claimOrder: Int
        get() = SLICE_CLAIM_ORDER

    /** 匹配精度（缺省同上）。 */
    protected open val matchPrecision: Int
        get() = SLICE_MATCH_PRECISION

    /**
     * 渲染前的可选钩子（测试死人开关用）。
     *
     * 生产恒为 null；[CustomTerminalSurface] 用它把既有 faultInjector 接进统一底座，
     * 保持「注入即抛、由注册表按包 + 片段摘除」的降级语义不变。
     */
    protected open val beforeRender: ((FragmentSnapshot) -> Unit)?
        get() = null

    /**
     * 生成本屏的绘制声明：先由 [decorTargetOf] 挑出装饰徽标目标，其余片段交给 [layerOf]。
     *
     * 同一片段只会有一条声明（DECOR 分支先判），否则同一片段会被两种声明各交付一次，
     * 画出两块互相重叠的槽位。
     *
     * @param screenKey 本帧屏指纹；函数键不在别名集合里时返回空表。
     * @param fragments 本帧片段快照。
     * @return 逐片段声明（顺序与入参一致）。
     */
    final override fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim> {
        if (!supports(screenKey.function)) {
            decorTargetId = null
            return emptyList()
        }
        val decorTarget = decorTargetOf(fragments)
        decorTargetId = decorTarget?.id
        return fragments.mapNotNull { fragment ->
            if (shouldSkipFragment(fragment)) return@mapNotNull null
            val layer = if (fragment === decorTarget) LayerKind.DECOR else layerOf(fragment)
            layer ?: return@mapNotNull null
            LayerClaim(
                packageId = packageId,
                fragmentId = fragment.id,
                layer = layer,
                priority = claimPriority,
                order = claimOrder,
                matchPrecision = matchPrecision,
                hitPolicy = hitPolicyOf(fragment, layer),
            )
        }
    }

    /**
     * 把一个片段渲染成槽位（无外部副作用：只读 frame 与声明期装饰计划，不写任何跨帧缓冲）。
     *
     * @param frame 片段帧（矩形为视口行，[FragmentFrame.visibleRowBase] 为换算基址）
     * @return 本片段这一帧的槽位；不在本切片职责内的片段种类返回空表
     */
    final override fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot> {
        val fragment = frame.fragment
        beforeRender?.invoke(fragment)
        val layer = if (fragment.id == decorTargetId) LayerKind.DECOR else layerOf(fragment)
        val payload = layer?.let { payloadOf(fragment, it) }
        val localSlot = if (layer == null || payload == null) {
            null
        } else if (layer == LayerKind.DECOR) {
            decorSlotOf(fragment, payload, slotIdOf(fragment.id))
        } else {
            panelSlotOf(
                fragment = fragment,
                layer = layer,
                payload = payload,
                slotId = slotIdOf(fragment.id),
                swallowHit = hitPolicyOf(fragment, layer) == HitPolicy.SWALLOW,
            )
        }
        val base = frame.visibleRowBase
        return localSlot?.let {
            listOf(it.copy(rowStart = it.rowStart + base, rowEnd = it.rowEnd + base))
        }.orEmpty()
    }

    /**
     * 稳定槽位 ID：instance 为 0 时用角色名，instance 大于 0 时拼上实例号。
     *
     * 同一帧里同角色多实例（例如两排按钮都属于 buttons）若都拿 role 当键，Compose 侧的
     * key 就撞在一起、重组时互相顶掉；这里把实例号并入 ID，让每个槽位在帧间保持稳定且唯一。
     *
     * @param id 片段身份
     * @return 槽位 ID
     */
    internal fun slotIdOf(id: FragmentId): String =
        if (id.instance > 0) id.role + "#" + id.instance else id.role

    /** 函数键是否命中本包别名集合（大小写不敏感）。 */
    protected fun supports(function: String): Boolean =
        normalizedFunctionNames.contains(function.trim().uppercase())

    /**
     * 本帧从头挑一个片段当装饰徽标：**第一个标题行**优先，本屏没有标题行时才退到第一个状态带。
     *
     * 标题行（原版的【】◆ 前缀行）是玩家认屏的第一眼锚点，徽标挂在那里不会盖住可点区域；
     * 状态带整条通常挤满数字，压上去会糊成一团。
     *
     * @param fragments 本帧片段快照
     * @return 徽标目标片段；本屏既无标题行也无状态带时返回 null
     */
    protected open fun decorTargetOf(fragments: List<FragmentSnapshot>): FragmentSnapshot? =
        fragments.firstOrNull { it.kind == FragmentKind.HEADER }
            ?: fragments.firstOrNull { it.kind == FragmentKind.STATUS_BAR }

    /**
     * 本屏接管哪些片段种类（返回 null = 本帧不声明该片段）。
     *
     * 缺省口径：带控件的按钮组、状态带、步进条都归 PANEL；其余交回原版。子类按屏幕语义收窄。
     *
     * @param fragment 片段快照
     * @return 该片段的图层；不接管返回 null
     */
    protected open fun layerOf(fragment: FragmentSnapshot): LayerKind? = when (fragment.kind) {
        FragmentKind.BUTTON_GROUP -> if (fragment.controls.isNotEmpty()) LayerKind.PANEL else null
        FragmentKind.STATUS_BAR, FragmentKind.STEPPER -> LayerKind.PANEL
        else -> null
    }

    /**
     * 命中策略：缺省只有 PANEL 层的按钮组吞触摸，其余一律放行（读数带与徽标都不该拦事件）。
     *
     * @param fragment 片段快照
     * @param layer 本次声明的图层
     * @return 命中策略
     */
    protected open fun hitPolicyOf(fragment: FragmentSnapshot, layer: LayerKind): HitPolicy =
        if (layer == LayerKind.PANEL && fragment.kind == FragmentKind.BUTTON_GROUP) {
            HitPolicy.SWALLOW
        } else {
            HitPolicy.FORWARD
        }

    /**
     * 显式允许接管带图元片段的开关（HYBRID-UI-W3B 阶段 2 §7-2）：缺省一律不接管。
     *
     * 只有「本屏面板本来就压在图片上、且子类确认铺底色不会盖掉内容」时才覆写返回 true。
     * 缺省 false 让含立绘 / 浮岛的片段自动避让，否则一张图会被纯色面板整块盖掉。
     *
     * @param fragment 片段快照（已确认 FragmentSnapshot.hasGraphic 为 true）
     * @return true = 本包仍显式接管该图文片段
     */
    protected open fun allowGraphicPanelOverride(fragment: FragmentSnapshot): Boolean = false

    /**
     * 避让钩子：带图元的片段默认不声明，把图和浮岛还给原版（HYBRID-UI-W3B 阶段 2 §7-2）。
     *
     * 判据是「本片段若被声明，会落在哪一层」：PANEL 与 DECOR 都会在本片段矩形上铺色（徽标虽小
     * 也会压住图右上角），所以两类都跳过；子类覆写 allowGraphicPanelOverride 可显式接管。
     * 无图元片段恒为 false，行为与阶段 1 完全一致。
     *
     * @param fragment 片段快照
     * @return true = 本帧不接管该片段
     */
    protected open fun shouldSkipFragment(fragment: FragmentSnapshot): Boolean {
        if (!fragment.hasGraphic || allowGraphicPanelOverride(fragment)) return false
        val plannedLayer = if (fragment.id == decorTargetId) LayerKind.DECOR else layerOf(fragment)
        return plannedLayer != null
    }

    /**
     * 片段 → 覆盖层载荷；不在本包职责内的种类返回 null（不生成槽位）。
     *
     * @param fragment 片段快照
     * @param layer 本次声明的图层（DECOR 一律出徽标）
     * @return 载荷；null = 本片段这帧不铺任何东西
     */
    protected open fun payloadOf(fragment: FragmentSnapshot, layer: LayerKind): HybridFragmentPayload? =
        if (layer == LayerKind.DECOR) {
            HybridFragmentPayload.DecorBadge(label = firstTextOf(fragment))
        } else {
            when (fragment.kind) {
                FragmentKind.STEPPER -> stepperPayloadOf(fragment)
                FragmentKind.BUTTON_GROUP -> buttonGroupPayloadOf(fragment).takeIf { it.buttons.isNotEmpty() }
                FragmentKind.STATUS_BAR -> statusBarPayloadOf(fragment)
                else -> null
            }
        }

}

/** 按钮组 / 状态带 / 步进条的槽位：矩形就是片段矩形；[swallowHit] 由声明期的命中策略决定。 */
private fun panelSlotOf(
    fragment: FragmentSnapshot,
    layer: LayerKind,
    payload: HybridFragmentPayload,
    slotId: String,
    swallowHit: Boolean,
): HybridFragmentSlot = HybridFragmentSlot(
    id = slotId,
    rowStart = fragment.rect.rowStart,
    rowEnd = fragment.rect.rowEnd,
    colStart = fragment.rect.colStart,
    colEnd = fragment.rect.colEnd,
    swallowHit = swallowHit,
    payload = payload,
    layer = layer,
)

/**
 * 装饰徽标的槽位：贴在目标片段**首行的右上角**，只有一行高、最多 [SLICE_BADGE_MAX_COLS] 列宽。
 *
 * 放右上角而不是占满整行：徽标是透明层（DECOR 不铺底色），盖住整行会让下面原版文字与徽标
 * 叠字；靠右挂一小块既保住「这是哪一屏」的锚点，又几乎不影响原有可读区域。
 */
private fun decorSlotOf(
    fragment: FragmentSnapshot,
    payload: HybridFragmentPayload,
    slotId: String,
): HybridFragmentSlot {
    val rect = fragment.rect
    return HybridFragmentSlot(
        id = slotId,
        rowStart = rect.rowStart,
        rowEnd = minOf(rect.rowEnd, rect.rowStart + SLICE_BADGE_ROWS),
        colStart = maxOf(rect.colStart, rect.colEnd - SLICE_BADGE_MAX_COLS),
        colEnd = rect.colEnd,
        swallowHit = false,
        payload = payload,
        layer = LayerKind.DECOR,
    )
}

/**
 * 步进片段的载荷：数值读数换算成进度条所需的上下限，两键各带原版按钮真值。
 *
 * 上下限口径：没有减键时当前值就是下限（减键禁用），有减键时下限放开到 0；
 * 没有加键时上限即当前值（加键禁用），有加键时上限至少是 当前值 + 1 —— 满值帧里
 * 读数上限与当前值相等，直接拿读数当上限会把加键一起灰掉，而原版此时明明还能加。
 */
private fun stepperPayloadOf(fragment: FragmentSnapshot): HybridFragmentPayload.Stepper {
    val gauge = fragment.gauge
    val current = gauge?.current ?: 0
    val dec = fragment.controls.firstOrNull { it.role == "dec" || it.role == "dec_big" }
    val inc = fragment.controls.firstOrNull { it.role == "inc" || it.role == "inc_big" }
    val min = if (dec == null) current else 0
    val gaugeMax = gauge?.max ?: current
    val max = if (inc == null) maxOf(current, gaugeMax) else maxOf(gaugeMax, current + 1)
    return HybridFragmentPayload.Stepper(
        label = gauge?.label?.takeIf { it.isNotBlank() } ?: fragment.title,
        value = current,
        min = min,
        max = max,
        decreaseToken = dec?.submitValue.orEmpty(),
        increaseToken = inc?.submitValue.orEmpty(),
    )
}

/** 按钮组载荷：逐控件映射（token 即原版按钮真值），透传提取器的分区标题（section）。 */
private fun buttonGroupPayloadOf(fragment: FragmentSnapshot): HybridFragmentPayload.ButtonGroup =
    HybridFragmentPayload.ButtonGroup(
        buttons = fragment.controls.map { HybridButtonSpec(token = it.submitValue, label = it.label) },
        heading = fragment.section,
    )

/**
 * 状态带载荷：主条读 [FragmentSnapshot.gauge]，同片其余读数（体力/气力/TSP/精力/酒气等）
 * 经 [FragmentSnapshot.extraGauges] 映射成紧凑副条。
 */
private fun statusBarPayloadOf(fragment: FragmentSnapshot): HybridFragmentPayload.StatusBar {
    val gauge = fragment.gauge
    val extra = fragment.extraGauges.map { item ->
        HybridGaugeSpec(label = item.label, current = item.current, max = item.max)
    }
    return if (gauge != null) {
        HybridFragmentPayload.StatusBar(
            title = gauge.label,
            value = gauge.current.toString() + " / " + gauge.max.toString(),
            progress = if (gauge.max > 0) gauge.current.toFloat() / gauge.max.toFloat() else 0f,
            extraItems = extra,
        )
    } else {
        HybridFragmentPayload.StatusBar(
            title = fragment.title,
            value = firstTextOf(fragment),
            progress = 0f,
            extraItems = extra,
        )
    }
}

/**
 * 原版屏内文本的首个非空行（徽标标签与状态读数都取它）。
 *
 * 刻意只取屏上已有的文字：徽标不引入新玩家可见文案，就不必进三语文案表（AGENTS §6）。
 *
 * @param fragment 源片段
 * @return 首个非空行；全文为空时退回片段标题
 */
private fun firstTextOf(fragment: FragmentSnapshot): String =
    fragment.fullText.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: fragment.title
