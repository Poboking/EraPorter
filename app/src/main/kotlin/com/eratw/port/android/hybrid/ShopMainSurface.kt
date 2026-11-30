package com.eratw.port.android.hybrid

import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.LayerKind

/** 语料里商店主菜单屏的函数名（引擎侧归一化为大写键）。 */
private const val SHOP_FUNCTION_NAME = "SHOW_SHOP"

/** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
private const val SHOP_PACKAGE_ID = "builtin.shop_main"

/**
 * SHOW_SHOP（商店主菜单）的片段接管面（HYBRID-UI-1 / W3-B）。
 *
 * 只认商店屏：其余屏的片段一律不声明（空声明 = 本帧不接管）。判据是屏指纹里的函数键，
 * 不看行形状 —— 商店行的形状（价格 / 售罄 / 分隔线）与其它功能屏高度相似，靠形状认屏会误接管。
 *
 * 三层分工沿用统一底座：按钮组 PANEL + SWALLOW、状态带 PANEL + FORWARD、标题行 DECOR + FORWARD。
 * 与训练指令屏同构，原 SliceSurfaceEngine 的共用内核已并入 [HybridSliceSurfaceBase]，
 * 两个屏不再各持一份引擎实例。
 */
class ShopMainSurface : HybridSliceSurfaceBase(SHOP_PACKAGE_ID, setOf(SHOP_FUNCTION_NAME)) {

    /** 商店屏只接管按钮组与状态带；步进条（若有）不属于本屏职责。 */
    override fun layerOf(fragment: FragmentSnapshot): LayerKind? = when {
        fragment.kind == FragmentKind.BUTTON_GROUP && fragment.controls.isNotEmpty() -> LayerKind.PANEL
        fragment.kind == FragmentKind.STATUS_BAR -> LayerKind.PANEL
        else -> null
    }

    companion object {
        /** 本包在注册表里的唯一标识（跨包仲裁与死手开关按它识别）。 */
        const val PACKAGE_ID: String = SHOP_PACKAGE_ID
    }
}
