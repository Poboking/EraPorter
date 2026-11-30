package com.eratw.port.android.hybrid

/**
 * 混合覆盖层提交的唯一门禁（HYBRID-REFACTOR-1 壳层收口，铁律 11）。
 *
 * 覆盖层上的按钮与输入必须和输入条/画面按钮走**同一条提交链**：宿主在否 → 此刻可提交否 →
 * 提交前贴底 → 真正提交（含输入栏镜像）。旧实现直接调 host.submitButton(text)：加载中、
 * 等待任意键、失败屏上点覆盖层按钮仍会往引擎灌一条提交（绕过 InputBarState.canSubmit），
 * 回看历史时提交后画面还停在旧位置（原版提交前先贴底）。
 *
 * 为什么单独成类而不是在 MainActivity 里写一串 if：这三道闸的先后与「不许短路」本身就是语义，
 * 收敛进一个不依赖 Android 的小类才能被单测直接钉住（app 侧没有 mock 框架）。
 *
 * 顺序即语义：先 canSubmit 再贴底 —— 被闸门拦下的点击不许顺手把画面拽到底部。
 *
 * @param hasHost 宿主是否已装载（无宿主 = 游戏没起来，提交是空转）
 * @param canSubmit 此刻是否可提交（[com.eratw.port.android.uikit.InputBarState.canSubmit]）
 * @param snapToBottom 提交前贴底（壳层传 ConsoleView.snapToBottomForSubmit(noFocusWait)，
 *   与 MainActivity.submitInput 既有提交链同一口径）
 * @param submitButton 真正提交（壳层传 MainActivity.submitButtonValue：内含输入栏镜像与二次 canSubmit）
 */
class HybridOverlaySubmitter(
    private val hasHost: () -> Boolean,
    private val canSubmit: () -> Boolean,
    private val snapToBottom: () -> Unit,
    private val submitButton: (String) -> Unit,
) {

    /**
     * 覆盖层上的一次提交。
     *
     * @param text 按钮真值 / 输入文本（原样透传，不做 trim 或改写）
     * @return true = 已交给提交链；false = 被门禁拦下（未贴底、未提交、未镜像）
     */
    fun submit(text: String): Boolean {
        if (!hasHost() || !canSubmit()) return false
        snapToBottom()
        submitButton(text)
        return true
    }
}
