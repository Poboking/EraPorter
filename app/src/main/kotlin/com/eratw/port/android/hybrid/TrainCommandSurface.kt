package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.LayerKind

/** 语料里训练指令屏的函数名（引擎侧归一化为大写键）。 */
private const val TRAIN_COMMAND_FUNCTION_NAME = "SHOW_USERCOM"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val TRAIN_COMMAND_PACKAGE_ID = "builtin.train_command"

/**
 * SHOW_USERCOM（训练指令 / 调教指令）的片段接管面（HYBRID-UI-1 / W3-B）。
 *
 * 与 [ShopMainSurface] 同构：同一条状态带、同一段标题行、同一片按钮网格，只是函数键与包标识
 * 不同，所以层序裁决与载荷映射全部复用 [HybridSliceSurfaceBase]，本类只做方言声明。
 *
 * 本屏按钮行的坑（真机帧已取证）：一行 4 颗、超过 4 颗就折行，用单行 Row 会直接裁掉后两行；
 * 折行由 HybridButtonGroupFragment 的 FlowRow 负责，本类只保证整片按钮一起交付。
 */
class TrainCommandSurface : HybridSliceSurfaceBase(TRAIN_COMMAND_PACKAGE_ID, setOf(TRAIN_COMMAND_FUNCTION_NAME)) {

    /** 训练指令屏只接管按钮组与状态带；步进条（若有）不属于本屏职责。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? = when {
        fragment.kind == FragmentKind.BUTTON_GROUP && fragment.controls.isNotEmpty() -> LayerKind.PANEL
        fragment.kind == FragmentKind.STATUS_BAR -> LayerKind.PANEL
        else -> null
    }

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = TRAIN_COMMAND_PACKAGE_ID
    }
}
