package com.eratw.port.android.hybrid

import java.util.Arrays

/**
 * 混合层单帧耗时预算账本（HYBRID-UI-W3B §7-7）。
 *
 * 只做一件事：把 [HybridRenderController.syncFrame] 每帧的耗时（纳秒）记进固定环形窗口，
 * 供诊断读出总帧数、超预算帧数、最近窗口的 p95 与历史最大耗时，用来回答「混合层会不会吃掉
 * 60fps 的 16ms 预算」。
 *
 * 分配纪律：[record] 是逐帧热路径，**零对象分配**——只写 long 与下标，不做装箱、不建集合、
 * 不打日志。[snapshot] 是只读查询（设置页 / 测试 / 诊断），才复制一份窗口排序算 p95。
 *
 * 线程口径：单写者（主帧泵 UI 线程）写、任意读者读；内部不加锁，读到的窗口可能正处于写入中，
 * 对诊断读数可接受。要严格一致就读两次取较新的那份。
 *
 * @param budgetNanos 单帧预算阈值（缺省 16ms，即 60fps 的帧预算）
 * @param windowSize 环形窗口样本数（缺省 240 帧，约 4 秒 @60fps）
 */
class HybridFrameBudgetTracker(
    val budgetNanos: Long = DEFAULT_BUDGET_NANOS,
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
) {

    init {
        require(windowSize > 0) { "窗口样本数必须为正：$windowSize" }
    }

    private val window = LongArray(windowSize)

    /** 查询期复用的排序缓冲（只在 [snapshot] 里用，不参与逐帧写入）。 */
    private val scratch = LongArray(windowSize)

    private var cursor: Int = 0
    private var filled: Int = 0
    private var totalFrames: Long = 0L
    private var overBudgetFrames: Long = 0L
    private var lastNanos: Long = 0L
    private var maxNanos: Long = 0L

    /**
     * 记一帧耗时（热路径，零分配）。
     *
     * @param durationNanos 本帧耗时；负值按 0 记（时钟回拨的防御）
     */
    fun record(durationNanos: Long) {
        val sample = if (durationNanos < 0L) 0L else durationNanos
        window[cursor] = sample
        cursor = (cursor + 1) % windowSize
        if (filled < windowSize) filled += 1
        totalFrames += 1
        if (sample > budgetNanos) overBudgetFrames += 1
        lastNanos = sample
        if (sample > maxNanos) maxNanos = sample
    }

    /**
     * 只读快照：总帧数、超预算帧数、最近一帧耗时、窗口 p95、历史最大耗时。
     *
     * @return 不可变快照；尚未记账时各读数为 0
     */
    fun snapshot(): FrameBudgetSnapshot {
        val count = filled
        if (count == 0) {
            return FrameBudgetSnapshot(
                totalFrames = totalFrames,
                overBudgetFrames = overBudgetFrames,
                lastNanos = lastNanos,
                maxNanos = maxNanos,
                p95Nanos = 0L,
                budgetNanos = budgetNanos,
                windowSamples = 0,
            )
        }
        System.arraycopy(window, 0, scratch, 0, count)
        Arrays.sort(scratch, 0, count)
        // nearest-rank：第 95 百分位（0 基下标），样本很少时退到最后一个样本。
        val p95Index = ((count - 1).toLong() * P95_PERCENT / PERCENT_SCALE).toInt()
        return FrameBudgetSnapshot(
            totalFrames = totalFrames,
            overBudgetFrames = overBudgetFrames,
            lastNanos = lastNanos,
            maxNanos = maxNanos,
            p95Nanos = scratch[p95Index],
            budgetNanos = budgetNanos,
            windowSamples = count,
        )
    }

    companion object {
        /** 60fps 的单帧预算：16ms。 */
        const val DEFAULT_BUDGET_NANOS: Long = 16_000_000L

        /** 缺省窗口样本数（约 4 秒 @60fps）。 */
        const val DEFAULT_WINDOW_SIZE: Int = 240

        /** p95 的百分位分子。 */
        private const val P95_PERCENT: Long = 95L

        /** 百分位分母。 */
        private const val PERCENT_SCALE: Long = 100L
    }
}

/**
 * 帧预算的只读快照。
 *
 * @property totalFrames 累计记账帧数（关态不计）
 * @property overBudgetFrames 累计超预算帧数
 * @property lastNanos 最近一帧耗时（纳秒）
 * @property maxNanos 历史最大单帧耗时（纳秒）
 * @property p95Nanos 最近窗口的 p95 耗时（纳秒）
 * @property budgetNanos 本账本采用的单帧预算（纳秒）
 * @property windowSamples 当前窗口里的有效样本数
 */
data class FrameBudgetSnapshot(
    val totalFrames: Long,
    val overBudgetFrames: Long,
    val lastNanos: Long,
    val maxNanos: Long,
    val p95Nanos: Long,
    val budgetNanos: Long,
    val windowSamples: Int,
) {

    /** 超预算帧占比；总帧数为 0 时按 0 处理。 */
    val overBudgetRatio: Float
        get() = if (totalFrames == 0L) 0f else overBudgetFrames.toFloat() / totalFrames.toFloat()

    /** 最近一帧是否落在预算内。 */
    val lastFrameWithinBudget: Boolean
        get() = lastNanos <= budgetNanos
}
