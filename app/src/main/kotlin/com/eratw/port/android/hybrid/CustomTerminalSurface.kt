package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentId
import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerKind

/** 语料里本屏的函数名（引擎侧归一化为大写键）。 */
private const val FUNCTION_NAME = "CUSTOM_TERMINAL"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val CUSTOM_TERMINAL_PACKAGE_ID = "builtin.custom_terminal"

/**
 * CUSTOM_TERMINAL（角色定制面板）的片段接管面（HYBRID-UI-1 / W2，垂直切片）。
 *
 * 接管范围只限本屏的步进条与按钮组：体力/気力两行各成一片、各带自己的数值读数，
 * 编辑按钮行折成一片按钮组。其余片段（标题、正文、面板）不在本包声明里，交回原版绘制。
 *
 * 声明/槽位骨架已收进 [HybridSliceSurfaceBase]（HYBRID-UI-W3B 阶段 1）：本类只保留本屏方言——
 * 认哪些片段种类、命中一律吞、以及测试死人开关。
 *
 * @param faultInjector 测试用死人开关：非空时每个片段的 [renderSlots] 先调它，
 *   抛异常即由注册表摘除该「包 + 片段」，用来验降级路径；生产传 null。
 */
class CustomTerminalSurface(
    private val faultInjector: ((FragmentId) -> Unit)? = null,
) : HybridSliceSurfaceBase(CUSTOM_TERMINAL_PACKAGE_ID, setOf(FUNCTION_NAME)) {

    /**
     * 把既有 faultInjector 接进统一底座的渲染前钩子（语义与重构前一致：本片段渲染前调用）。
     *
     * 适配只做一次（构造期）：底座钩子按片段快照回调，而既有测试开关只关心片段身份，
     * 这里把 id 取出来再转发，避免在逐帧热路径上反复建 lambda。
     */
    private val renderGuard: ((FragmentSnapshot) -> Unit)? =
        faultInjector?.let { inject -> { fragment: FragmentSnapshot -> inject(fragment.id) } }

    override val beforeRender: ((FragmentSnapshot) -> Unit)?
        get() = renderGuard

    /** 本屏只接管步进条与带控件的按钮组；状态带（若有）交回原版。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? = when {
        fragment.kind == FragmentKind.STEPPER -> LayerKind.PANEL
        fragment.kind == FragmentKind.BUTTON_GROUP && fragment.controls.isNotEmpty() -> LayerKind.PANEL
        else -> null
    }

    /** 本屏接管的所有片段都消费触摸：步进条两键与编辑按钮都靠覆盖层提交原版按钮真值。 */
    override fun hitPolicyOf(fragment: FragmentSnapshot, layer: LayerKind): HitPolicy =
        if (layer == LayerKind.PANEL) HitPolicy.SWALLOW else HitPolicy.FORWARD

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = CUSTOM_TERMINAL_PACKAGE_ID
    }
}
