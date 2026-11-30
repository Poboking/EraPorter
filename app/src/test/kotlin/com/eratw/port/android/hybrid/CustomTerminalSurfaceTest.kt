package com.eratw.port.android.hybrid

import com.eratw.port.core.screen.ScreenKey
import com.eratw.port.core.screen.ScreenKeyBuilder
import com.eratw.port.core.screen.ScreenRow
import com.eratw.port.core.screen.ScreenRowControl
import com.eratw.port.render.RenderLine
import com.eratw.port.render.TextRun
import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.frame.FragmentExtractor
import com.eratw.port.render.frame.FragmentFrame
import com.eratw.port.render.frame.FragmentSnapshot
import com.eratw.port.render.frame.LayerClaim
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.ScreenRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语料里本屏的函数键（与 CustomTerminalSurface 的匹配口径一致）。 */
private const val FUNCTION_KEY = "CUSTOM_TERMINAL"

/** 非本屏的函数键：用来验声明只落在本屏。 */
private const val OTHER_KEY = "TITLE"

/** 体力步进片段的身份（gauge 标签即角色名）。 */
private const val HP_ROLE = "stepper.体力"

/** 気力步进片段的身份。 */
private const val MP_ROLE = "stepper.気力"

/** 夹具进度条格数（原版 BASE_BAR 的 28 格）。 */
private const val BAR_CELLS = 28

/** 原版两个步进按钮的可见文本。 */
private const val DEC_LABEL = "[－]"
private const val INC_LABEL = "[＋]"

/** 原版四个步进按钮的真值（CUSTOM_BASE_BUTTON 的 token）。 */
private const val HP_DEC_TOKEN = 1000L
private const val HP_INC_TOKEN = 1001L
private const val MP_DEC_TOKEN = 1002L
private const val MP_INC_TOKEN = 1003L

/** 体力读数：初始值与提交一次 1001 之后的值。 */
private const val HP_BASE = 2000
private const val HP_BUMPED = 2100

/** 死人开关的异常文案。 */
private const val FAULT = "注入故障"

/** 夹具用的进度条正文（真帧里这一串是带颜色的方块）。 */
private const val BAR = "▅"

/** 与 ConsoleGridMetricsTest 同一组几何，可见行基址取 0 便于槽位直接落进视口。 */
private fun metrics(): ConsoleGridMetrics = ConsoleGridMetrics(
    contentLeftPx = 0f,
    contentTopPx = 0f,
    cellWidthPx = 8f,
    lineHeightPx = 16f,
    visibleRowBase = 0,
    viewportRows = 40,
    viewportCols = 120,
)

/** 一行纯文本。 */
private fun textRow(text: String): RenderLine = ScreenRows.textLine(text)

/** 分隔线（DRAWLINE）。 */
private fun dividerRow(): RenderLine = ScreenRows.line(ScreenRows.run("─".repeat(68)))

/** 读数文本：与 BASE_BAR 的 ( 2000/ 2000) 同形（数字宽度 5 右对齐）。 */
private fun reading(current: Int, max: Int): String =
    " (" + current.toString().padStart(5) + "/" + max.toString().padStart(5) + ")"

/** 一行步进条：标签 + 进度条 + 读数 + 两个步进按钮（null 表示该方向已退化）。 */
private fun stepperRow(label: String, current: Int, max: Int, dec: Long?, inc: Long?): RenderLine {
    val runs = mutableListOf(
        ScreenRows.run("  " + label),
        ScreenRows.run(BAR.repeat(BAR_CELLS)),
        ScreenRows.run(reading(current, max)),
    )
    runs += if (dec == null) ScreenRows.run(DEC_LABEL) else ScreenRows.button(DEC_LABEL, dec)
    runs += if (inc == null) ScreenRows.run(INC_LABEL) else ScreenRows.button(INC_LABEL, inc)
    return ScreenRows.line(*runs.toTypedArray())
}

/** 编辑按钮行：五个按钮同排（原版 [2000] 至上 [9999] 那一族）。 */
private fun editRow(): RenderLine = ScreenRows.line(
    ScreenRows.button("[2000]", 2000L),
    ScreenRows.run(" "),
    ScreenRows.button("[3000]", 3000L),
    ScreenRows.run(" "),
    ScreenRows.button("[4000]", 4000L),
    ScreenRows.run(" "),
    ScreenRows.button("[5000]", 5000L),
    ScreenRows.run(" "),
    ScreenRows.button("[9999]", 9999L),
)

/** 高度还原 CUSTOM_TERMINAL 的一帧：两道分隔线夹住两条步进条与编辑按钮行。 */
private fun frameRows(hp: Int, hpMax: Int): List<RenderLine> = listOf(
    dividerRow(),
    textRow("  角色定制"),
    dividerRow(),
    stepperRow("体力", hp, hpMax, HP_DEC_TOKEN, HP_INC_TOKEN),
    stepperRow("気力", HP_BASE, HP_BASE, MP_DEC_TOKEN, MP_INC_TOKEN),
    editRow(),
    dividerRow(),
    textRow("　[9999] 设定完毕"),
)

/** 一帧的三件套：活屏、屏指纹、提取出的片段。 */
private class Frame(
    val screen: ConsoleScreen,
    val key: ScreenKey,
    val fragments: List<FragmentSnapshot>,
)

/**
 * 按活屏按钮命中表重建屏指纹（生产帧同口径：带控件的行才判成步进/按钮行）。
 *
 * 只喂文本的 buildTexts 会把每行判成正文，提取器复用指纹时就看不到步进与按钮行。
 */
private fun keyOf(screen: ConsoleScreen): ScreenKey {
    val texts = screen.snapshotText()
    val offset = screen.hitRowBase - screen.visibleRowBase
    val controls = Array(texts.size) { mutableListOf<ScreenRowControl>() }
    for (target in screen.buttons.all()) {
        val row = target.row + offset
        if (row in texts.indices) {
            controls[row] += ScreenRowControl(
                label = target.label.orEmpty(),
                submitValue = target.value.toString(),
                colStart = target.colStart,
                colEnd = target.colEnd,
            )
        }
    }
    return ScreenKeyBuilder.build(
        FUNCTION_KEY,
        texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
    )
}

/** 造一帧（提取链与生产同一条：ScreenKeyBuilder 出指纹，FragmentExtractor 出片段）。 */
private fun frameOf(hp: Int, hpMax: Int): Frame {
    val rows = frameRows(hp, hpMax)
    val screen = ConsoleScreen(clientWidth = 120, maxLog = 200, heightLines = 40)
    screen.submit(rows)
    val key = keyOf(screen)
    return Frame(screen, key, FragmentExtractor.extract(screen, key))
}

/**
 * 驱动控制器的那条生产链：注册本包、开闸、单拍同步。
 *
 * 槽位不再由接管面自己攒（旧 drainSlots 已删），只能从 [HybridRenderController.syncFrame] 的
 * 返回态里拿 —— 这样测试钉的就是真实交付路径，而不是测试自己拼的槽位。
 */
private fun deliver(
    surface: HybridSlotSurface,
    frame: Frame,
    revision: Long = 1L,
    enabled: Boolean = true,
): Pair<HybridRenderController, HybridOverlayState> {
    val controller = HybridRenderController()
    controller.registerSurface(CustomTerminalSurface.PACKAGE_ID, surface)
    controller.setEnabled(enabled)
    return controller to controller.syncFrame(frame.screen, FUNCTION_KEY, revision, metrics())
}

/** 记账用的包装面：验证关态一次都不调。 */
private class CountingSurface(
    private val inner: HybridSlotSurface = CustomTerminalSurface(),
) : HybridSlotSurface {

    var claimsCalls: Int = 0
        private set

    var renderCalls: Int = 0
        private set

    override fun buildClaims(screenKey: ScreenKey, fragments: List<FragmentSnapshot>): List<LayerClaim> {
        claimsCalls += 1
        return inner.buildClaims(screenKey, fragments)
    }

    override fun renderSlots(frame: FragmentFrame): List<HybridFragmentSlot> {
        renderCalls += 1
        return inner.renderSlots(frame)
    }
}

/**
 * CUSTOM_TERMINAL 垂直切片的闭环钉子（HYBRID-UI-1 / W2 Lane A，HYBRID-REFACTOR-1 P0-3 适配）。
 *
 * 用真控制器 + 真注册表 + 真提取链 + 真接管面跑五件事：关态零调用、开态槽位与按钮真值、
 * 提交 1001 后体力 2100 的同身份帧、死人开关只摘体力并放行命中、坏帧之后不留上一帧的残槽位。
 */
class CustomTerminalSurfaceTest {

    @Test
    fun offStateDeliversNothing() {
        val frame = frameOf(HP_BASE, HP_BASE)
        val surface = CountingSurface()
        val (_, state) = deliver(surface, frame, enabled = false)
        assertFalse(state.enabled)
        assertEquals(0, surface.claimsCalls)
        assertEquals(0, surface.renderCalls)
    }

    @Test
    fun onStatePlacesSteppersAndButtonGroup() {
        val frame = frameOf(HP_BASE, HP_BASE)
        val claims = CustomTerminalSurface().buildClaims(frame.key, frame.fragments)
        assertEquals(3, claims.size)
        val otherKey = ScreenKeyBuilder.buildTexts(OTHER_KEY, frame.screen.snapshotText())
        assertTrue(CustomTerminalSurface().buildClaims(otherKey, frame.fragments).isEmpty())

        val (_, state) = deliver(CustomTerminalSurface(), frame)
        assertTrue(state.enabled)
        val slots = state.slots
        assertEquals(claims.size, slots.size)
        val hp = slots.first { it.id == HP_ROLE }
        val payload = hp.payload as HybridFragmentPayload.Stepper
        assertEquals("体力", payload.label)
        assertEquals(HP_BASE, payload.value)
        assertEquals(HP_DEC_TOKEN.toString(), payload.decreaseToken)
        assertEquals(HP_INC_TOKEN.toString(), payload.increaseToken)
        assertTrue(payload.value > payload.min)
        assertTrue(payload.value < payload.max)
        val group = slots.first { it.payload is HybridFragmentPayload.ButtonGroup }
        val buttons = (group.payload as HybridFragmentPayload.ButtonGroup).buttons
        assertEquals(5, buttons.size)
        assertEquals("2000", buttons.first().token)
        assertEquals("[9999]", buttons.last().label)
        val placed = state.placedSlots()
        assertEquals(slots.size, placed.size)
    }

    @Test
    fun increaseTokenCarriesIntoTheBumpedFrame() {
        val base = frameOf(HP_BASE, HP_BASE)
        val bumped = frameOf(HP_BUMPED, HP_BUMPED)
        assertEquals(base.key.stableId, bumped.key.stableId)
        val controller = HybridRenderController()
        controller.registerSurface(CustomTerminalSurface.PACKAGE_ID, CustomTerminalSurface())
        controller.setEnabled(true)
        controller.syncFrame(base.screen, FUNCTION_KEY, 1L, metrics())

        val state = controller.syncFrame(bumped.screen, FUNCTION_KEY, 2L, metrics())
        val stepper = state.slots.first { it.id == HP_ROLE }.payload as HybridFragmentPayload.Stepper
        assertEquals(HP_BUMPED, stepper.value)
        assertEquals(HP_INC_TOKEN.toString(), stepper.increaseToken)
    }

    @Test
    fun faultOnHpDegradesOnlyThatFragment() {
        val frame = frameOf(HP_BASE, HP_BASE)
        val hp = frame.fragments.first { it.id.role == HP_ROLE }
        val mp = frame.fragments.first { it.id.role == MP_ROLE }
        val surface = CustomTerminalSurface { id ->
            if (id.role == HP_ROLE) throw IllegalStateException(FAULT)
        }
        val (controller, state) = deliver(surface, frame)
        assertEquals(1, requireNotNull(controller.lastDeliveryReport()).failures)
        assertTrue(state.slots.none { it.id == HP_ROLE })
        assertTrue(state.slots.any { it.id == MP_ROLE })
        assertTrue(state.slots.any { it.payload is HybridFragmentPayload.ButtonGroup })
        assertFalse(controller.interceptHit(hp.rect.rowStart, hp.rect.colStart))
        assertTrue(controller.interceptHit(mp.rect.rowStart, mp.rect.colStart))
    }

    @Test
    fun failingFrameLeavesNoStaleSlotFromThePreviousFrame() {
        val frame = frameOf(HP_BASE, HP_BASE)
        val faulting = CustomTerminalSurface { id ->
            if (id.role == HP_ROLE) throw IllegalStateException(FAULT)
        }
        val controller = HybridRenderController()
        controller.setEnabled(true)
        controller.registerSurface(CustomTerminalSurface.PACKAGE_ID, CustomTerminalSurface())
        val healthy = controller.syncFrame(frame.screen, FUNCTION_KEY, 1L, metrics())
        assertTrue(healthy.slots.any { it.id == HP_ROLE })

        controller.registerSurface(CustomTerminalSurface.PACKAGE_ID, faulting)
        val broken = controller.syncFrame(frame.screen, FUNCTION_KEY, 2L, metrics())
        assertTrue(broken.slots.none { it.id == HP_ROLE })
        assertTrue(broken.slots.any { it.id == MP_ROLE })
    }
}
