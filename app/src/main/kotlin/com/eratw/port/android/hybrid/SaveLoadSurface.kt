package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.HitPolicy
import com.eratw.port.render.frame.LayerKind

/** 语料里存读档屏的真实函数键（隨時操作存檔.ERB:6 的 @Real_Time_Save，归一化为大写）。 */
private const val REAL_TIME_SAVE_FUNCTION_NAME = "REAL_TIME_SAVE"

/** 存档方向的历史别名（保留，防老语料用另一套函数名进同一屏）。 */
private const val SAVEGAME_FUNCTION_NAME = "SAVEGAME"

/** 读档方向的历史别名（同上）。 */
private const val LOADGAME_FUNCTION_NAME = "LOADGAME"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val SAVE_LOAD_PACKAGE_ID = "builtin.save_load"

/**
 * Real_Time_Save / SAVEGAME / LOADGAME（存读档管理屏）的片段接管面（HYBRID-UI-W3B 阶段 1）。
 *
 * 屏上真值：标题行 `□ 存档管理 □`、一行模式按钮、一列槽位按钮、底部翻页。本包只接管
 * 按钮组（模式 + 槽位 + 翻页，PANEL + SWALLOW），以及标题行右上角的徽标（DECOR + FORWARD）。
 *
 * 槽位行**不能按行拆成多个按钮组**：提取器给的是一片，覆盖层按 FlowRow 排；
 * 拆行会让「第 N 槽在第 N 行」这个玩家心智模型失效，也会让翻页按钮掉到列表中间。
 *
 * 装饰目标只认标题行，不退到状态带：存读档屏上没有状态带语义，硬挂徽标会压在槽位提示上。
 */
class SaveLoadSurface : HybridSliceSurfaceBase(
    SAVE_LOAD_PACKAGE_ID,
    setOf(REAL_TIME_SAVE_FUNCTION_NAME, SAVEGAME_FUNCTION_NAME, LOADGAME_FUNCTION_NAME),
) {

    /** 只接管带控件的按钮组（模式 / 槽位 / 翻页）；其余交回原版。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? =
        if (fragment.kind == FragmentKind.BUTTON_GROUP && fragment.controls.isNotEmpty()) LayerKind.PANEL else null

    /** 按钮组吞触摸：覆盖层按钮必须能把原版真值提交回引擎。 */
    override fun hitPolicyOf(fragment: FragmentSnapshot, layer: LayerKind): HitPolicy =
        if (layer == LayerKind.PANEL) HitPolicy.SWALLOW else HitPolicy.FORWARD

    /** 徽标只挂标题行（本屏没有可当锚点的状态带）。 */
    override fun decorTargetOf(fragments: List<FragmentSnapshot>): FragmentSnapshot? =
        fragments.firstOrNull { it.kind == FragmentKind.HEADER }

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = SAVE_LOAD_PACKAGE_ID
    }
}
