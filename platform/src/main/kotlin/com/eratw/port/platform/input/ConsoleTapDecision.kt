package com.eratw.port.platform.input

/**
 * 控制台里一次**单击**的判据：这一击该收起输入栏、该交按钮值、该补回车，还是该被拒。
 *
 * ## 为什么把这段判据抽出来
 *
 * 它原来整段长在 `MainActivity.handleConsoleTap`（app 模块，无 Robolectric、零 JVM 覆盖）。
 * 2026-11 的「点 `+` 弹出的子选单里点选项没反应」前后修了三轮都没打中，验收口径本身是
 * 主要责任人：那一段的四条分支里任何一条判假都表现为**静默吞点击**，屏上什么也不会说，
 * 而它一次自动化断言都没有。抽成纯函数之后每个分支都能钉一条用例。
 *
 * ## 各道判据的原版依据
 *
 * 1. **输入栏展开时第一击只收栏**：移植壳层自有行为（对齐原 Compose 遮罩），不落值；
 * 2. **混合覆盖层已吞这一击** ⇒ 什么都不做（HYBRID-REFACTOR-1 P0-1）。覆盖层命中闸判定
 *    SWALLOW 时，这一击属于覆盖片段：它既不该落到空白点击策略（那会补一次回车并把视口
 *    拽回底部），也不该被记成 no-host / 世代 / 可提交这类「引擎侧拒收」—— 覆盖层是壳层
 *    自己的交互面，引擎那条链根本没参与。优先级紧跟收栏之后，理由与 1 同构：两者都是
 *    壳层自有交互，不到引擎面前；
 * 3. **没命中任何按钮** ⇒ 走 [BlankTapPolicy]（`MainWindow.cs:806-820`）；
 * 4. **命中的值不在当前世代** ⇒ 丢弃。原版判据是按钮对象的
 *    `Generation == lastButtonGeneration`（`EmueraConsole.cs:2439`、`:2456`、`:2724`、
 *    `:2740`），上一页没滚出屏幕的按钮点不动；
 * 5. **当前不可提交**（宿主停转 / 非等待抢跑，[InputBarState.canSubmit]）⇒ 丢弃；
 *    原版 `PressButton` 在非等待态直接不落值（`MainWindow.cs:824-849` 与
 *    `EmueraConsole.cs:1188`/`:1246` 的世代反查同序）。
 *
 * 顺序照原实现原样保留：**先收栏，再看覆盖层吞点，再判宿主，再命中，再世代，最后可提交**。
 * 会改这一点的只有原版行为变化，不是本地口味 —— 顺序变了，「输入栏展开时点中按钮」
 * 这类组合的分诊结果就变了。
 */
object ConsoleTapDecision {

    /** 这一击被丢掉的原因；写进事件日志后，真机一份日志就能定位是哪一道闸。 */
    enum class Refusal(val code: String) {
        /** 宿主还没挂上（装载期 / 停转后），这一击没人收。 */
        NO_HOST("no-host"),

        /** 命中了一颗按钮，但它的世代不是当前世代（上一页没滚出屏幕的旧按钮）。 */
        NOT_CURRENT_GENERATION("stale-generation"),

        /** 命中的是当前世代的按钮，但此刻不接受提交（[InputBarState.canSubmit] 为 false）。 */
        NOT_SUBMITTABLE("not-submittable"),
        ;

        companion object {
            fun fromCode(code: String): Refusal? = entries.firstOrNull { it.code == code }
        }
    }

    /** 一次单击的去向。[hitButton] 供 `TouchGestureController.noteTapExecuted` 的双击判定用。 */
    sealed interface Outcome {
        /** 输栏展开：收起它，本轮不落值。 */
        data object CollapseInputBar : Outcome

        /** 没命中按钮：交给 [BlankTapPolicy]。 */
        data object BlankTap : Outcome

        /**
         * 覆盖层片段已消费这一击（HYBRID-REFACTOR-1 P0-1）：壳层什么都不做。
         *
         * 与 [CollapseInputBar] 一样**不算命中按钮**（[hitButton] 为 false）：覆盖层吞掉的
         * 那一击不该喂给双击判定，否则在覆盖面上连点两下会被当成「双击原版按钮区」。
         */
        data object OverlaySwallowed : Outcome

        /** 命中当前世代按钮且可提交：把这个值交出去。 */
        data class Submit(val value: String) : Outcome

        /** 丢掉这一击。[value] 是命中的值（没命中时为 null），只用于日志。 */
        data class Refused(val reason: Refusal, val value: String?) : Outcome
    }

    /**
     * @param inputBarVisible 输入栏此刻是否展开（壳层 `shell.inputVisible`）
     * @param hasHost 宿主是否就绪（`GameHost` 已挂上）
     * @param hit 渲染侧命中得到的提交值；未命中为 null
     * @param currentGeneration [hit] 是否为当前世代按钮的值
     * @param canSubmit 此刻能否提交（[InputBarState.canSubmit]）
     * @param overlaySwallowed 覆盖层片段已消费这一击（[`CanvasConsoleView.tap`] 的
     *   `swallowedByOverlay`）；缺省 false = 无覆盖层时行为逐字不变
     */
    fun decide(
        inputBarVisible: Boolean,
        hasHost: Boolean,
        hit: String?,
        currentGeneration: Boolean,
        canSubmit: Boolean,
        overlaySwallowed: Boolean = false,
    ): Outcome = when {
        inputBarVisible -> Outcome.CollapseInputBar
        overlaySwallowed -> Outcome.OverlaySwallowed
        !hasHost -> Outcome.Refused(Refusal.NO_HOST, hit)
        hit == null -> Outcome.BlankTap
        !currentGeneration -> Outcome.Refused(Refusal.NOT_CURRENT_GENERATION, hit)
        !canSubmit -> Outcome.Refused(Refusal.NOT_SUBMITTABLE, hit)
        else -> Outcome.Submit(hit)
    }

    /** 这一击算不算「命中按钮」：与旧实现 `TapResult.hitButton = submitted != null` 同口径。 */
    fun hitButton(outcome: Outcome): Boolean = when (outcome) {
        is Outcome.Submit -> true
        is Outcome.Refused -> outcome.value != null
        Outcome.BlankTap, Outcome.CollapseInputBar, Outcome.OverlaySwallowed -> false
    }
}
