package com.eratw.port.android

import java.util.concurrent.atomic.AtomicReference

/**
 * `mods/rt2/` 写权限的单飞闸（A-4）：一个进程内同一时刻只许一条导入链动手。
 *
 * 为什么要有这一层：补丁导入（`SettingsActivity.runModImport`）与市场「装进游戏」
 * （[com.eratw.port.android.market.MarketGameBridge.importInstalled]）是两条互不相识的
 * 入口，各自的单飞闸分属不同的 owner（Activity 私有 `AtomicBoolean` / 市场覆盖层的 UI
 * 状态），而两条链最终汇到同一个无锁的 [ModArtifactTransaction.commit]（`commit` 全文
 * 没有 `synchronized` / `ReentrantLock` / `AtomicReference`）。
 *
 * 闸放在这里而不是 Activity 字段：导入线程跨 Activity 实例存活时，实例字段的闸会随
 * 实例一起失效（`AndroidManifest.xml:154-155` 自述 SAF 全屏界面会让设置页走
 * stopped/销毁），只有进程级单例拦得住后来者。
 *
 * 语义（确定性、可单测，不依赖线程时序）：
 * - 空闸上 [tryEnter] 成功；闸被占时**立刻返回 false**，不排队 —— 一次导入是十几秒
 *   编译，排队等于让玩家对着不动的界面等第二轮。
 * - 同一 owner 重入也返回 false（CAS 换不掉已被占的值）；调用方必须成对 release。
 * - [release] 只对持有者生效；非持有者调用是 no-op，绝不把别人的闸清掉。
 */
class ModRt2WriteGate {

    /** 闸的占用者。新增入口先在此登记，避免用字符串 owner 拼错。 */
    enum class Writer {
        /** 设置页 SAF 补丁导入（`SettingsActivity.runModImport`）。 */
        SAF_IMPORT,

        /** 市场「装进游戏」（`MarketGameBridge.importInstalled`）。 */
        MARKET_BRIDGE,

        /** 设置页「重新编译」原位替换（`ModRecompiler.recompile` → `replaceArtifacts`）。 */
        RECOMPILE,
    }

    private val holder = AtomicReference<Writer?>(null)

    /** 当前占用者；null = 空闲。诊断/上屏用。 */
    fun owner(): Writer? = holder.get()

    /** 闸是否被占（与 [owner] 同一份真源，不另存一份布尔）。 */
    val isBusy: Boolean
        get() = holder.get() != null

    /** 尝试占用；成功 true。被占（含同一 owner 重入）时 false，不等待。 */
    fun tryEnter(owner: Writer): Boolean = holder.compareAndSet(null, owner)

    /** 释放；只有当前持有者调用才生效，其余一律 no-op。 */
    fun release(owner: Writer) {
        holder.compareAndSet(owner, null)
    }

    /**
     * 把**整段写相位**包在闸里：抢到闸才跑 [block]，抢不到跑 [onBusy] 并原样返回它的结果。
     *
     * 为什么不让调用点自己成对 `tryEnter`/`release`：一次导入的写盘不止四件套 `commit`
     * 一处（还有 `saveArtifact` 的 chara / 侧车、`finalizeCodeArtifact`、`stagedAssets.commit`），
     * 调用点漏一次 release 就是闸永久占用，漏一次 tryEnter 就是两条链交叉写同一批正式名。
     * 包成助手后「进闸 → 干活 → 出闸」只有一个形状，异常也由 finally 兜住。
     *
     * [onBusy] 负责给出口一个**可辨结果**（导入失败面 / 桥的忙态句 / 重编的 Skipped），
     * 本函数不替调用方编文案、不改盘面。
     */
    inline fun <T> withWriter(owner: Writer, onBusy: () -> T, block: () -> T): T {
        if (!tryEnter(owner)) return onBusy()
        try {
            return block()
        } finally {
            release(owner)
        }
    }

    /**
     * 异步版 [withWriter]（设置页两条导入入口都是裸 `Thread` + 回 UI 线程，不阻塞点击）：
     * 抢到闸后先跑 [beforeLaunch]（仍在调用线程 = UI 线程，用于置「导入中」状态），再起
     * [threadName] 线程跑 [block]；线程退出（正常或异常）由 finally 归还闸。抢不到闸跑
     * [onBusy] 并返回 false —— 此时 [beforeLaunch] 与 [block] 一次都不跑，界面上不留半截状态。
     *
     * 为什么不让调用点自己 `tryEnter` + 线程里 `release`：异步入口是最容易漏配对的地方
     * （漏 release 就是闸永久占用，用户得杀进程才能再导入一次）。包进助手后「进闸 →
     * 起线程 → 线程收尾归还」只有一个形状。
     */
    inline fun withWriterAsync(
        owner: Writer,
        threadName: String,
        onBusy: () -> Unit,
        crossinline beforeLaunch: () -> Unit = {},
        crossinline block: () -> Unit,
    ): Boolean {
        if (!tryEnter(owner)) {
            onBusy()
            return false
        }
        // 起跑前一步若自己炸了，闸不能留在「已占」态：收回闸再把异常原样抛出。
        runCatching(beforeLaunch).onFailure { release(owner) }.getOrThrow()
        Thread({
            try {
                block()
            } finally {
                release(owner)
            }
        }, threadName).start()
        return true
    }
}

/**
 * 生产用的进程级单例：`:app` 与 `:mod-host` 在同一个 Android 进程、同一个
 * ClassLoader 里，两条入口拿到的是同一个对象。
 *
 * 测试里不要用这个单例（用例之间会串），直接 `ModRt2WriteGate()` 新建。
 */
val RT2_WRITE_GATE: ModRt2WriteGate = ModRt2WriteGate()
