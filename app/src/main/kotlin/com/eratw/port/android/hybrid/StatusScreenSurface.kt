package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerKind

/** 语料里状态屏的函数键（INFO.ERB，引擎侧归一化为大写）。 */
private const val STATUS_FUNCTION_NAME = "SHOW_STATUS"

/** 状态屏展开版函数键（同一屏的另一种调用形态）。 */
private const val STATUS_BODY_FUNCTION_NAME = "SHOW_STATUS_BODY"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val STATUS_SCREEN_PACKAGE_ID = "builtin.status_screen"

/**
 * SHOW_STATUS / SHOW_STATUS_BODY（状态屏）的片段接管面（HYBRID-UI-W3B 阶段 1）。
 *
 * 原版状态屏信息密度极高（日期、地点、能力、体力/気力/法力全挤在一屏），但它**不能整屏重排**：
 * 正文与右侧立绘是这一屏的语义主体，重画等于重做整个游戏的信息架构。所以本包只动两条最外缘：
 * 顶部标题行的徽标（玩家认屏锚点）与状态带的读数条（数字可读性），其余一律让回原版绘制。
 *
 * 关键约束：状态带是 PANEL + FORWARD —— 画出可读条，但**不吞触摸**。原版状态屏上点状态带
 * 会走进能力显示 / 换装链，吞掉就把玩家的路断了。
 */
class StatusScreenSurface : HybridSliceSurfaceBase(
    STATUS_SCREEN_PACKAGE_ID,
    setOf(STATUS_FUNCTION_NAME, STATUS_BODY_FUNCTION_NAME),
) {

    /** 只接管状态带；正文、地点行、立绘区域全部交回原版（它们不算本包声明的片段种类）。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? =
        if (fragment.kind == FragmentKind.STATUS_BAR) LayerKind.PANEL else null

    /** 本屏没有任何片段吞触摸：状态带底下压着原版的能力显示 / 换装入口。 */
    override fun hitPolicyOf(fragment: FragmentSnapshot, layer: LayerKind): HitPolicy = HitPolicy.FORWARD

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = STATUS_SCREEN_PACKAGE_ID
    }
}
