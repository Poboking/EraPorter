package com.eratw.port.android

import android.util.Log
import com.eratw.port.modhost.ModHostLog

/**
 * 把纯 JVM 的 [ModHostLog] 门面挂到 logcat 上（Wave 2A 壳层装配）。
 *
 * 为什么需要这一层：Mod 领域代码正在下沉到 `:mod-host`，那个模块铁律 4 禁止任何 android 包
 * import，于是领域层只往 [ModHostLog.sink] 发日志、不决定往哪儿写；「往 logcat 写」这条策略
 * 是本文件唯一的职责，装配点是进程入口 [EratwApplication.onCreate] 的一行调用。
 *
 * 级别映射用 [Log] 自己的常量（不写裸数字）：门面按 VERBOSE < DEBUG < INFO < WARN < ERROR
 * 升序发，这里逐档翻成对应的 priority；[Throwable] 附在第二条里（[Log.getStackTraceString]
 * 的文本），与原先 `Log.w(tag, msg, error)` 的 logcat 形态一致。
 *
 * 挂不上不影响业务：门面自身吞 sink 异常，未挂时回落 java.util.logging。
 */
internal object ModHostLogSink {

    /** 装配失败那行的 logcat tag（与 [EratwApplication] 其余装配 tag 同前缀口径）。 */
    const val LOG_TAG: String = "EratwModLog"

    /** 幂等装配：进程入口一次，重复调用只是换一份等价 lambda。 */
    fun install() {
        ModHostLog.sink = { level, tag, message, error ->
            val priority = priorityOf(level)
            Log.println(priority, tag, message)
            if (error != null) Log.println(priority, tag, Log.getStackTraceString(error))
        }
    }

    /** 门面级别到 android.util.Log priority 的逐档映射。 */
    private fun priorityOf(level: ModHostLog.Level): Int = when (level) {
        ModHostLog.Level.VERBOSE -> Log.VERBOSE
        ModHostLog.Level.DEBUG -> Log.DEBUG
        ModHostLog.Level.INFO -> Log.INFO
        ModHostLog.Level.WARN -> Log.WARN
        ModHostLog.Level.ERROR -> Log.ERROR
    }
}
