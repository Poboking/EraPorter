package com.eratw.port.android

import com.eratw.port.platform.storage.ModStore
import java.security.MessageDigest

/**
 * 文件职责（E3 纯搬移）：导入链的**失败收口与包身份派生**——纯函数，不碰盘、不碰相位、
 * 不读配置。三处口子共用同一套「折成 [ModImportOutcome.Failed]」与「同集合重导 = 同
 * packageId」的口径，搬在一起是为了让这两条不变量只有一处可改。
 *
 * 搬迁时的可见性调整：`failed` / `unexpectedFailure` 原为类内 private 成员，现为
 * [ModImportController] 的 internal 扩展；`packageIdFor` 由成员改为 internal 扩展；
 * 六个 packageId 常量留在 companion（`internal const`），扩展与 `assetPackageIdFor` 共用同一份，
 * 不复制第二套。行为零变化。
 */


/**
 * 包身份稳定派生（M2-4 裁定 3）：[ModPackageInventory.PACKAGE_ID_PREFIX] +
 * sha256(排序后 diskName 列表 join '\n') 前 8 位十六进制。同集合重导 = 同 packageId =
 * 原地替换；稳定身份键归 M1-4，本函数不承担跨包身份语义。
 */
internal fun ModImportController.packageIdFor(diskNames: List<String>): String {
    val joined = diskNames
        .sortedWith { a, b -> ModStore.compareNames(a, b) }
        .joinToString("\n")
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(joined.toByteArray(Charsets.UTF_8))
    val hex = StringBuilder(ModImportController.PACKAGE_ID_BYTES * ModImportController.HEX_CHARS_PER_BYTE)
    for (i in 0 until ModImportController.PACKAGE_ID_BYTES) {
        val v = digest[i].toInt() and ModImportController.BYTE_MASK
        hex.append(ModImportController.PACKAGE_ID_HEX[v ushr ModImportController.NIBBLE_BITS])
            .append(ModImportController.PACKAGE_ID_HEX[v and ModImportController.NIBBLE_MASK])
    }
    return ModPackageInventory.PACKAGE_ID_PREFIX + hex
}

/** 失败的统一收口：消息上屏（I7 可定位），异常只进日志面（由调用方决定是否记 logcat）。 */
/**
 * 折成失败面。[cause] 可空：**预期内**的失败（加密包还没给密码）不发散栈——
 * 那是正常玩家流程，不是异常；其余一律带 cause 给取证。
 */
internal fun ModImportController.failed(
    kind: ModImportFailureKind,
    message: String,
    cause: Throwable? = null,
): ModImportOutcome.Failed {
    cause?.printStackTrace()
    return ModImportOutcome.Failed(kind, message)
}

