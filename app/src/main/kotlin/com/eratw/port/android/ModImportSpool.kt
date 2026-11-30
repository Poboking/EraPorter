package com.eratw.port.android

import java.io.File
import java.io.InputStream

/**
 * MOD 导入的**落盘暂存**（D3）：SAF 选中的整包先流式写到 `cacheDir/modimport-spool/` 下的
 * 临时文件，导入链只持文件句柄，不再把 N 个包的字节同时钉在堆上。
 *
 * ## 为什么（峰值口径）
 *
 * 改前：选 10 个包 ⇒ `readBounded` 把每个包整份读成 `ByteArray` 并留在 `picked` 列表里，
 * 直到玩家确认或关页；峰值常驻 = **Σ 包体**（10 × 4 MiB = 40 MiB，`PickedModFile.residentBytes`
 * 直接量得到）。改后：列表里只留 `File`，常驻 = 0；导入时逐包现读，任意时刻最多一个包在堆上。
 *
 * ## 生命周期
 *
 * 一个选择一个目录（[newSelection] 先清旧的再建新的）；覆盖层关掉 / 换一批选择 / 导入结束
 * 都调 [clear]。暂存里放的是**玩家自己刚选的文件**的原字节（与 `cacheDir` 里其它临时件同性质），
 * 不进玩家可见目录、不跨会话保留。
 */
internal object ModImportSpool {

    /** 暂存目录名（在 `cacheDir` 下；测试用同一常量认目录）。 */
    internal const val DIR_NAME: String = "modimport-spool"

    /** 流式复制的读块（64 KiB，与 [UriNames.readBoundedBytes] 同档）。 */
    private const val BUFFER_BYTES: Int = 64 * 1024

    /** 暂存根目录（调用方传 `context.cacheDir`）。 */
    fun dirOf(cacheDir: File): File = File(cacheDir, DIR_NAME)

    /**
     * 开一批新选择：清掉上一批的暂存、建空目录并返回。
     *
     * 不清的理由一个都没有——上一批的字节只服务于上一批的预览/重试；新选择一来，它们既
     * 不该继续占盘，也不该被误读成这一批的输入。
     */
    fun newSelection(cacheDir: File): File {
        val dir = dirOf(cacheDir)
        deleteTree(dir)
        dir.mkdirs()
        return dir
    }

    /** 清空暂存（关覆盖层 / 弃用当前选择）。不存在时是空操作。 */
    fun clear(cacheDir: File) {
        deleteTree(dirOf(cacheDir))
    }

    /**
     * 把 [input] 流式写进 [target]：**边读边写，不整份进堆**。
     *
     * 超 [maxBytes] 立刻收手并删掉半截文件返回 null——与 `UriNames.readBoundedBytes` 的
     * 「先累加、后判上限、不返回部分数据」逐字同序（同一份上限，同一份失败口径）。
     */
    fun copyBounded(input: InputStream, maxBytes: Long, target: File): Long? {
        target.parentFile?.mkdirs()
        var total = 0L
        var overflow = false
        val buffer = ByteArray(BUFFER_BYTES)
        target.outputStream().use { out ->
            var read = input.read(buffer)
            // 单个 break（detekt LoopWithTooManyJumpStatements）：读尽自然退出，超限才 break。
            while (read >= 0) {
                total += read
                if (total > maxBytes) {
                    overflow = true
                    break
                }
                out.write(buffer, 0, read)
                read = input.read(buffer)
            }
        }
        // 半截文件必须在**关流之后**删：Windows 上打开着的文件删不掉（单测在这里红过一次）。
        if (overflow) {
            target.delete()
            return null
        }
        return total
    }

    /** 递归删除（自底向上；删不掉也不抛——暂存在缓存目录，系统随时可能自己清）。 */
    fun deleteTree(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) deleteTree(child) else child.delete()
        }
        dir.delete()
    }
}
