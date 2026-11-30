package com.eratw.port.modhost

import java.util.logging.Level as JavaLevel
import java.util.logging.Logger

/**
 * 纯 JVM 的 Mod 领域日志门面（Wave 2A 下沉）。
 *
 * 为什么需要它：Mod 领域的诊断 / 导入 / 卸载代码原先直接调 `android.util.Log`，而这些文件
 * 正在（或将要）下沉到纯 JVM 的 `:mod-host` —— 该模块铁律 4 禁止任何 android 包 import。
 * 于是把「往哪儿写」收敛成一个可注入的出口，领域代码只认本门面。
 *
 * 分层口径：
 *   * 领域层（本模块）**只发日志**，不含写入策略；
 *   * 壳层在进程启动时把 [sink] 挂成 `android.util.Log` 的适配器，即可让这些日志照旧进
 *     logcat（标签与级别原样保留）；
 *   * 桌面 / 纯 JVM 单测不挂 [sink]，自动回落到 [java.util.logging.Logger]，不依赖 Android 桩。
 *
 * [sink] 用 `@Volatile` 单点写、多线程读：挂载只发生在启动早期，读侧无锁。
 * 传入的 [Throwable] 由 sink 自行决定怎么上屏（logcat 走 `Log.w(tag, msg, error)`）。
 */
object ModHostLog {

    /**
     * 日志级别（按 VERBOSE < DEBUG < INFO < WARN < ERROR 升序，壳层适配器按此顺序自行映射到
     * `android.util.Log` 的常量上 —— 本模块不认识 Android 的数值）。
     */
    enum class Level {
        VERBOSE,
        DEBUG,
        INFO,
        WARN,
        ERROR,
    }

    /**
     * 壳层日志出口；null = 未挂载，回落 [java.util.logging]。
     *
     * 签名与 `android.util.Log` 的四参数形态一一对应，挂载实现通常是壳层里的十来行
     * （app 侧 `ModHostLogSink`：逐档把 [Level] 翻成 `android.util.Log` 的 priority，
     * 再 `Log.println` 一条正文、一条栈）。
     */
    @Volatile
    var sink: ((level: Level, tag: String, message: String, error: Throwable?) -> Unit)? = null

    /** 未挂载时的回落出口（纯 JVM，桌面测试与 vmdbg 一类的装置直接可用）。 */
    private val fallback: Logger = Logger.getLogger("com.eratw.port.modhost")

    /** 冗长日志。 */
    fun v(tag: String, message: String, error: Throwable? = null) = log(Level.VERBOSE, tag, message, error)

    /** 调试日志。 */
    fun d(tag: String, message: String, error: Throwable? = null) = log(Level.DEBUG, tag, message, error)

    /** 常规信息。 */
    fun i(tag: String, message: String, error: Throwable? = null) = log(Level.INFO, tag, message, error)

    /** 告警：可恢复的异常路径（删除失败、残留待 GC 等）。 */
    fun w(tag: String, message: String, error: Throwable? = null) = log(Level.WARN, tag, message, error)

    /** 错误：需要取证定位的失败。 */
    fun e(tag: String, message: String, error: Throwable? = null) = log(Level.ERROR, tag, message, error)

    /**
     * 单点出口：挂了 [sink] 就走它，否则回落 JUL。
     *
     * sink 自身的异常在这里吞掉 —— 日志门面绝不允许把业务路径打挂
     * （照 `android.util.Log` 的「写日志不抛」口径）。
     */
    fun log(level: Level, tag: String, message: String, error: Throwable? = null) {
        val target = sink
        if (target != null) {
            runCatching { target(level, tag, message, error) }
            return
        }
        fallback.log(toJavaLevel(level), "[$tag] $message", error)
    }

    /** 枚举到 JUL 级别的映射（回落路径专用）。 */
    private fun toJavaLevel(level: Level): JavaLevel = when (level) {
        Level.VERBOSE -> JavaLevel.FINEST
        Level.DEBUG -> JavaLevel.FINE
        Level.INFO -> JavaLevel.INFO
        Level.WARN -> JavaLevel.WARNING
        Level.ERROR -> JavaLevel.SEVERE
    }
}
