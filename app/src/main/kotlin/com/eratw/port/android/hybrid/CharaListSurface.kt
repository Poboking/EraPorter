package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerKind

/** 语料里角色列表屏的函数键（能力表示.ERB，引擎侧归一化为大写）。 */
private const val CHARA_LIST_FUNCTION_NAME = "SHOW_CHARA_LIST"

/** 角色列表屏的明细版函数键（同一屏的另一种调用形态）。 */
private const val CHARA_LIST_DT_FUNCTION_NAME = "SHOW_CHARA_LIST_DT"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val CHARA_LIST_PACKAGE_ID = "builtin.chara_list"

/**
 * SHOW_CHARA_LIST / SHOW_CHARA_LIST_DT（角色列表屏）的片段接管面（HYBRID-UI-W3B 阶段 1）。
 *
 * 这一屏是「选人」操作面：标题带统计（符合条件 N 名）、每行一个角色、底部翻页。三层各管一摊：
 * - 标题行 / 统计带 PANEL + FORWARD：读出「N名 M/K」这类窗口读数，但不吞触摸，原版点标题仍有效；
 * - 角色选择按钮组 PANEL + SWALLOW：覆盖层逐按钮提交原版真值，点哪行就是选哪行；
 * - 标题徽标 DECOR + FORWARD：透明小徽标挂右角，标出「这是角色列表」。
 *
 * 与状态屏的差别全在「按钮组要不要吞触摸」：这里吞（否则覆盖层按钮点了没反应），
 * 状态屏不吞（那里状态带底下压着原版的其它链接）。
 *
 * **分页与角色行同属按钮组**：提取器把连续的按钮行合成一片，翻页按钮跟在角色行后面；
 * 二者共用 PANEL + SWALLOW，点击靠各自 token 区分，不需要本类分流。
 */
class CharaListSurface : HybridSliceSurfaceBase(
    CHARA_LIST_PACKAGE_ID,
    setOf(CHARA_LIST_FUNCTION_NAME, CHARA_LIST_DT_FUNCTION_NAME),
) {

    /** 接管状态带（统计读数）与带控件的按钮组（角色行 + 翻页）；正文交回原版。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? = when (fragment.kind) {
        FragmentKind.STATUS_BAR -> LayerKind.PANEL
        FragmentKind.BUTTON_GROUP -> if (fragment.controls.isNotEmpty()) LayerKind.PANEL else null
        else -> null
    }

    /** 按钮组吞触摸（选人必须生效），状态带放行（原版标题上的入口要用）。 */
    override fun hitPolicyOf(fragment: FragmentSnapshot, layer: LayerKind): HitPolicy =
        if (layer == LayerKind.PANEL && fragment.kind == FragmentKind.BUTTON_GROUP) {
            HitPolicy.SWALLOW
        } else {
            HitPolicy.FORWARD
        }

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = CHARA_LIST_PACKAGE_ID
    }
}
