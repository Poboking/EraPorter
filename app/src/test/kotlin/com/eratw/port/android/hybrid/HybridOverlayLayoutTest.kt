package com.eratw.port.android.hybrid

import android.content.SharedPreferences
import com.eratw.port.android.UiPrefs
import com.eratw.port.render.canvas.ConsoleGridMetrics
import com.eratw.port.render.frame.LayerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖层布局与命中判定的纯 JVM 钉子（HYBRID-UI-1 / A4）。
 *
 * app 没有 Robolectric，Compose 本体不在这里跑；所以把「关态短路、矩形换算、
 * 滚动裁剪、命中吞/透、顶层优先、偏好缺省」全部收敛成纯函数断言，Compose 宿主
 * 只做装配。键名与缺省由 UiPrefs.internal 层直测，不经过 Context。
 */
class HybridOverlayLayoutTest {

    /** 与 ConsoleGridMetricsTest 同一组几何：正文左沿 10、顶沿 20、半角 8×16、10 行 × 40 列。 */
    private fun metrics(): ConsoleGridMetrics = ConsoleGridMetrics(
        contentLeftPx = 10f,
        contentTopPx = 20f,
        cellWidthPx = 8f,
        lineHeightPx = 16f,
        visibleRowBase = 100,
        viewportRows = 10,
        viewportCols = 40,
    )

    private fun slot(
        id: String,
        rowStart: Int,
        rowEnd: Int,
        swallowHit: Boolean,
        cols: IntRange = 0 until 10,
        layer: LayerKind = LayerKind.PANEL,
    ): HybridFragmentSlot = HybridFragmentSlot(
        id = id,
        rowStart = rowStart,
        rowEnd = rowEnd,
        colStart = cols.first,
        colEnd = cols.last + 1,
        swallowHit = swallowHit,
        payload = HybridFragmentPayload.InfoCard(title = "info", lines = emptyList()),
        layer = layer,
    )

    private fun state(vararg slots: HybridFragmentSlot, enabled: Boolean = true): HybridOverlayState =
        HybridOverlayState(enabled = enabled, metrics = metrics(), slots = slots.toList())

    @Test
    fun offStateHasNoPlacementAndNeverSwallows() {
        assertTrue(HybridOverlayState.OFF.placedSlots().isEmpty())
        assertFalse(HybridOverlayState.OFF.swallowsHit(34f, 52f))
    }

    @Test
    fun disabledStateShortCircuitsEvenWithSlots() {
        val disabled = state(slot("a", 102, 104, swallowHit = true), enabled = false)
        assertTrue(disabled.placedSlots().isEmpty())
        assertFalse(disabled.swallowsHit(40f, 60f))
    }

    @Test
    fun visibleSlotMapsToExactPixelRect() {
        val placed = state(slot("a", 102, 104, swallowHit = true, cols = 3 until 7)).placedSlots()
        assertEquals(1, placed.size)
        assertEquals(34f, placed[0].rect.leftPx)
        assertEquals(52f, placed[0].rect.topPx)
        assertEquals(66f, placed[0].rect.rightPx)
        assertEquals(84f, placed[0].rect.bottomPx)
    }

    @Test
    fun scrolledSlotIsClippedAndFullyScrolledSlotIsDropped() {
        val placed = state(
            slot("partial", 98, 103, swallowHit = true, cols = 0 until 2),
            slot("gone", 80, 90, swallowHit = true),
        ).placedSlots()
        assertEquals(1, placed.size)
        assertEquals("partial", placed[0].slot.id)
        assertEquals(20f, placed[0].rect.topPx)
        assertEquals(68f, placed[0].rect.bottomPx)
    }

    @Test
    fun hitInsideSwallowingSlotIsConsumedAndEdgesAreOpen() {
        val overlay = state(slot("a", 102, 104, swallowHit = true, cols = 3 until 7))
        assertTrue(overlay.swallowsHit(40f, 60f))
        assertFalse(overlay.swallowsHit(20f, 60f))
        assertFalse(overlay.swallowsHit(66f, 60f))
        assertFalse(overlay.swallowsHit(40f, 84f))
    }

    @Test
    fun forwardSlotNeverConsumesTheHit() {
        val overlay = state(slot("a", 102, 104, swallowHit = false))
        assertFalse(overlay.swallowsHit(40f, 60f))
    }

    @Test
    fun laterDeclaredSlotWinsTheOverlap() {
        val swallowed = slot("top", 102, 104, swallowHit = true)
        val forwarded = slot("cover", 102, 104, swallowHit = false)
        assertTrue(state(forwarded, swallowed).swallowsHit(40f, 60f))
        assertFalse(state(swallowed, forwarded).swallowsHit(40f, 60f))
    }

    @Test
    fun placedSlotKeepsPayloadForRendering() {
        val payload = HybridFragmentPayload.Stepper(
            label = "好感",
            value = 3,
            min = 0,
            max = 10,
            decreaseToken = "好感-1",
            increaseToken = "好感+1",
        )
        val placed = HybridOverlayState(
            enabled = true,
            metrics = metrics(),
            slots = listOf(
                HybridFragmentSlot("step", 102, 104, 0, 6, swallowHit = true, payload = payload),
            ),
        ).placedSlots()
        assertEquals(payload, placed[0].slot.payload)
    }

    @Test
    fun missingMetricsMeansNoPlacement() {
        val state = HybridOverlayState(
            enabled = true,
            metrics = null,
            slots = listOf(slot("a", 102, 104, swallowHit = true)),
        )
        assertNull(state.placedSlots().firstOrNull())
        assertFalse(state.swallowsHit(40f, 60f))
    }

    @Test
    fun slotsArePaintedBaseThenPanelThenDecorWhateverTheDeclarationOrder() {
        // 声明顺序刻意打乱：DECOR 最先声明、BASE 最后声明，绘制序仍必须是 BASE → PANEL → DECOR。
        val placed = state(
            slot("decor", 102, 103, swallowHit = false, layer = LayerKind.DECOR),
            slot("panel", 102, 104, swallowHit = true, layer = LayerKind.PANEL),
            slot("base", 100, 110, swallowHit = false, layer = LayerKind.BASE),
        ).placedSlots()
        assertEquals(listOf("base", "panel", "decor"), placed.map { it.slot.id })
    }

    @Test
    fun sameLayerKeepsDeclarationOrderBecauseSortIsStable() {
        val first = slot("first", 102, 104, swallowHit = true)
        val second = slot("second", 103, 105, swallowHit = true)
        assertEquals(listOf("first", "second"), state(first, second).placedSlots().map { it.slot.id })
        assertEquals(listOf("second", "first"), state(second, first).placedSlots().map { it.slot.id })
    }

    @Test
    fun decorOnTopStillForwardsTheHit() {
        // DECOR 画在最上面但它是穿透层：命中判定取最顶层那一块，它的 swallowHit=false ⇒ 放行，
        // 不会因为下面那层 PANEL 要求吞触摸就把这一击吃掉（层序与命中策略是两件事）。
        val overlay = state(
            slot("panel", 102, 104, swallowHit = true, layer = LayerKind.PANEL),
            slot("decor", 102, 103, swallowHit = false, layer = LayerKind.DECOR),
        )
        assertFalse(overlay.swallowsHit(40f, 60f))
    }

    @Test
    fun legacySevenArgumentSlotDefaultsToPanelLayer() {
        val legacy = HybridFragmentSlot(
            "legacy",
            102,
            104,
            0,
            6,
            swallowHit = true,
            payload = HybridFragmentPayload.InfoCard(title = "info", lines = emptyList()),
        )
        assertEquals(LayerKind.PANEL, legacy.layer)
    }

    @Test
    fun legacyPayloadConstructorsKeepTheirOldShape() {
        val status = HybridFragmentPayload.StatusBar(title = "所持金", value = "￥999", progress = 0.5f)
        assertTrue(status.extraItems.isEmpty())
        val group = HybridFragmentPayload.ButtonGroup(
            listOf(HybridButtonSpec(token = "100", label = "主菜单")),
        )
        assertEquals("", group.heading)
    }

    @Test
    fun gaugeSpecNormalizesProgressAndTreatsZeroMaxAsEmpty() {
        assertEquals(0.5f, HybridGaugeSpec("体力", 50, 100).progress)
        assertEquals(1f, HybridGaugeSpec("体力", 120, 100).progress)
        assertEquals(0f, HybridGaugeSpec("体力", 10, 0).progress)
        assertEquals(0f, HybridGaugeSpec("体力", -5, 100).progress)
    }

    @Test
    fun hybridUiPrefDefaultsToFalseAndPersists() {
        val sp = FakeSharedPreferences()
        assertFalse(UiPrefs.readHybridUiEnabled(sp))
        assertFalse(sp.contains("hybrid_ui_enabled"))

        UiPrefs.writeHybridUiEnabled(sp, true)
        assertTrue(UiPrefs.readHybridUiEnabled(sp))
        assertTrue(sp.contains("hybrid_ui_enabled"))

        UiPrefs.writeHybridUiEnabled(sp, false)
        assertFalse(UiPrefs.readHybridUiEnabled(sp))
    }

    /** 内存版 SharedPreferences：只服务偏好键读写，不依赖 Android 实现。 */
    private class FakeSharedPreferences : SharedPreferences {
        val map = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map

        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues

        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            map[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = HashMap<String?, Any?>()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor {
                pending[key] = values
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                pending.remove(key)
                map.remove(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                pending.clear()
                map.clear()
                return this
            }

            override fun commit(): Boolean {
                flush()
                return true
            }

            override fun apply() = flush()

            private fun flush() {
                for ((k, v) in pending) if (k != null) map[k] = v
                pending.clear()
            }
        }
    }
}
