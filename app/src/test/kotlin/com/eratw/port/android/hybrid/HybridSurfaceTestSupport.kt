package com.eratw.port.android.hybrid

import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.frame.FragmentFrame
import com.eratw.port.render.frame.FragmentId
import com.eratw.port.render.frame.FragmentKind
import com.eratw.port.render.frame.FragmentRect
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenScene

/**
 * 本波新测试共用的夹具与度量构造。
 *
 * 纯 JVM 单测没有 Robolectric，也没有 ConsoleScreen.gridMetrics 这类测试扩展，所以这里把
 * 坐标桥快照、片段快照与交付帧的构造各收一处：每个测试只关心自己的用例参数，不重复抄 6 个计量字段。
 */

/** 100x20 视口、8x16 像素格的坐标桥快照（与既有控制器用例同口径）。 */
internal fun testMetrics(
    visibleRowBase: Int = 0,
    viewportRows: Int = 20,
    viewportCols: Int = 100,
): ConsoleGridMetrics = ConsoleGridMetrics(
    contentLeftPx = 0f,
    contentTopPx = 0f,
    cellWidthPx = 8f,
    lineHeightPx = 16f,
    visibleRowBase = visibleRowBase,
    viewportRows = viewportRows,
    viewportCols = viewportCols,
)

/** 开态控制器：只注册被测包，避免别的内置面在断言里抢声明。 */
internal fun enabledController(vararg surfaces: Pair<String, HybridSlotSurface>): HybridRenderController {
    val controller = HybridRenderController()
    controller.setEnabled(true)
    for ((packageId, surface) in surfaces) controller.registerSurface(packageId, surface)
    return controller
}

/** 手工片段帧（直接测 renderSlots 的底座用例用；屏对象只作占位，底座不读它）。 */
internal fun frameFor(
    fragment: FragmentSnapshot,
    visibleRowBase: Int = 0,
    screen: ConsoleScreen = ConsoleScreen(clientWidth = 100, maxLog = 10, heightLines = 5),
): FragmentFrame = FragmentFrame(
    epoch = 1L,
    screenKey = null,
    fragment = fragment,
    visibleRowBase = visibleRowBase,
    screen = screen,
    scene = ScreenScene(),
    clockMs = 0L,
)

/**
 * 手工片段快照：身份 + 种类 + 矩形是必填三件真值，其余（实例号 / 控件 / 读数 / 文本）
 * 由用例按需 copy，避免一个十参工厂让每个调用点都得回头核对参数序。
 */
internal fun snapshotOf(
    key: String,
    role: String,
    kind: FragmentKind,
    rect: FragmentRect,
): FragmentSnapshot = FragmentSnapshot(
    id = FragmentId(screenKey = key, role = role),
    rect = rect,
    kind = kind,
    title = role,
)
