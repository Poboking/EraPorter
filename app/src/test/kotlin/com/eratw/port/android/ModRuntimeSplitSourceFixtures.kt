package com.eratw.port.android

/**
 * Wave 2H 拆分后的装配面源码读取夹具。
 *
 * `ModRuntimeAssembly.kt` 已拆成同包五文件：装配壳、协作类、会话、侧车存储、预载接线。
 * 各源码面哨兵原本只读这一个文件；这里按固定顺序合并读取，原判据（子串存在 / 计数 /
 * 前后下标）语义不变。顺序取原单文件里的物理先后，跨文件的**绝对**下标比较因此仍成立。
 *
 * 任一份读不到即判红——不许静默少读一份让断言成立（拆分前缺失是 readText 直接抛）。
 */
internal object ModRuntimeSplitSourceFixtures {

    /** 拆分后的五个主源文件名（顺序 = 原单文件内的物理先后）。 */
    val FILE_NAMES: List<String> = listOf(
        "ModRuntimeAssembly.kt",
        "ModSessionCoordination.kt",
        "ModRuntimeSession.kt",
        "ModSidecarStoragePort.kt",
        "ModEntityPreloadWiring.kt",
    )

    /**
     * 合并读取五个主源（CRLF 归一，段间留一个空行避免末行与下行粘连）。
     *
     * [readOne] 就是各用例自己的源码读取器（工作目录口径各不相同，故由调用方注入）。
     */
    fun merged(readOne: (String) -> String): String =
        FILE_NAMES.joinToString("\n") { name ->
            val text = readOne(name).replace("\r\n", "\n")
            check(text.isNotBlank()) { "主源码为空：" + name }
            text
        }
}
