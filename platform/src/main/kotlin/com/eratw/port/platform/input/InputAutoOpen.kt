package com.eratw.port.platform.input

/**
 * 取值等待「自动浮出输入条」的判据 —— 纯逻辑，不碰 Android API（可 JVM 单测）。
 *
 * ## 为什么要这条闸
 * 原版文本框是 MainWindow 的**常驻子控件**：字段在 `MainWindow.cs:112`，经 `TextBox`
 * 属性暴露（`:210`），每次重算窗口尺寸都钉在客户区最下一行（`:727-728`），全仓没有一处
 * `Visible` 开关。也就是说走到 `INPUT` / `INPUTS` 时，原版玩家的光标**已经**在框里，
 * 敲字就能交。移植侧 2026-10-23 把输入条收成「右上角键盘图标 / 底边抓手唤出」之后，
 * 出现了一条只有输入条能解、但屏上**没有任何东西提示它存在**的死路：
 *
 * - eraKanColle 标题 screen 的 `[0] 开始新游戏` 是可点的（右栏芯片镜像了
 *   `TITLE.ERB:84-85` 的 `PRINTL [0]/[1]`，点一下就把值交给 `TITLE.ERB:88` 的 `INPUT`）；
 * - 交掉之后 `@EVENTFIRST` 打出「请输入提督的姓名」并 `CALL INPUTS_SELECT, 16`
 *   （`SYSTEM_NEWGAME.ERB:72`、`:75`）—— 这是一次**字符串取值等待**，屏上没有任何 `[N]`；
 * - 于是右栏空（「本屏没有可点选项」）、键盘图标收着、指纹/坐标全落空 ⇒ 玩家看到的是
 *   「标题屏点不动」。
 *
 * ## 三条判据（同时成立才浮出）
 * 1. [InputBarState.canSubmit]：宿主在跑且确实在等。原版没有「等不到」这一档，
 *    禁用档（演示屏 / VM 已停）浮出输入条只会给出一个交不出去的框。
 * 2. [InputBarState.textConsumed] 且**不是** [InputBarState.pointerWait]：这是要靠
 *    **键盘文本**推进的取值等待（`INPUT` / `INPUTS` / `TINPUT` 系 / `INPUTANY`）。
 *    - WAIT 系（`EnterKey` / `AnyKey`）不算：它们有「继续」脚钮与点画面两条通道
 *      （`EmueraConsole.cs:324-343`、`MainWindow.cs:806`），`textConsumed` 已排除；
 *    - 抢跑（`isPrerun`，没有等待方）不算：那时脚本在跑 `AWAIT_UI` / `GETTEXTBOX` 轮询，
 *      浮出输入条是噪音，`canSubmit` 已排除；
 *    - `INPUTMOUSEKEY` / 带鼠标参数的 `INPUT` 不算（[InputBarState.pointerWait]）：它们
 *      由指针事件推进（`EmueraConsole.cs:1290-1346`、`MainWindow.cs:828`），壳层的
 *      点击通道已经在喂 `RESULT:0..5` 与按钮值，弹键盘只会挡住被点的画面。
 * 3. `hasOptions == false`：右栏有芯片时点一下就是一次提交（eraTW 的 `[N]` 菜单全是这条路），
 *    再浮出输入条等于把键盘糊在菜单上 —— 那是**本次修复要避免的回归**，不是修复。
 *
 * ## 去抖（[Tracker]）
 * 等待点有单调身份（`GameHost.inputWaitGeneration`）。等待点刚变的 [SETTLE_MS] 内先不动，
 * 因为换页那一帧 `shell.chips` 还可能是上一页的旧值（选项扫描有 250 ms 节流）：
 * 立刻浮出会在「有芯片的页面」上误弹键盘。
 *
 * 同一个等待点只浮**一次**（`openedGen`）：玩家手动收起之后不许再弹回来 —— 那会把
 * 「我关掉了它」变成一场拉锯。换到下一个等待点（`INPUT` 被非法值打回、或脚本前进到
 * 下一句）身份就变了，闸重新打开。
 */
object InputAutoOpen {

    /**
     * 等待点稳定多久才允许浮出（毫秒）。
     *
     * 下限取壳层选项扫描周期（`MainActivity.OPTION_SCAN_MS` = 250 ms）的两倍：扫描是
     * 节流的，换页那一帧之后至少还要一整拍才能确定「这一页真的没有芯片」。
     */
    const val SETTLE_MS: Long = 600L

    /**
     * 这一屏是否「只能靠打字往下走」。
     *
     * @param state 当前输入条状态（[InputBarState.of] 的产物）
     * @param hasOptions 右栏当前是否有可点芯片（`ShellState.chips` 非空）
     */
    fun needsTyping(state: InputBarState, hasOptions: Boolean): Boolean =
        state.canSubmit && state.textConsumed && !state.pointerWait && !hasOptions

    /**
     * 去抖 + 同一等待点只放行一次的跟踪器（宿主每帧调 [shouldOpen]）。
     *
     * 无状态会误弹（换页那一拍 chips 还没到位），带状态又会和玩家的手动收起草命 ——
     * 所以「去抖」与「每等待点一次」都在这里，宿主只需要照返回值写
     * `shell.inputVisible = true`。
     */
    class Tracker(private val settleMs: Long = SETTLE_MS) {

        /** 去抖窗口挂在哪个等待点上（`Long.MIN_VALUE` = 还没起窗）。 */
        private var gen: Long = Long.MIN_VALUE

        /** 该等待点进入「可浮出」态的时刻（[shouldOpen] 的 nowMs 口径）。 */
        private var sinceMs: Long = 0L

        /** 已经自动浮出过的等待点（同一等待点不再浮）。 */
        private var openedGen: Long = Long.MIN_VALUE

        /**
         * 这一拍要不要浮出输入条。
         *
         * 返回 true 时内部**已经**记账（同一 `waitGen` 下次返回 false），宿主不必再去重。
         *
         * @param waitGen 等待点身份（`GameHost.inputWaitGeneration`，单调）
         * @param nowMs 单调时钟毫秒（`SystemClock.uptimeMillis` / 单测的假时钟）
         */
        fun shouldOpen(
            state: InputBarState,
            hasOptions: Boolean,
            waitGen: Long,
            nowMs: Long,
        ): Boolean {
            if (!needsTyping(state, hasOptions)) {
                // 不可浮出的那一拍只清去抖窗口：openedGen 留着，避免「芯片闪没了一下」
                // 就把同一个等待点重新算成「没浮过」，把玩家刚收起的条又弹回来。
                gen = Long.MIN_VALUE
                sinceMs = 0L
                return false
            }
            if (waitGen == openedGen) return false
            if (waitGen != gen) {
                gen = waitGen
                sinceMs = nowMs
                return false
            }
            if (nowMs - sinceMs < settleMs) return false
            openedGen = waitGen
            return true
        }
    }
}
