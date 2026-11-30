package com.eratw.port.android

import android.content.Intent
import android.net.Uri

/**
 * B3 系统分享 / 直开导入的 intent 解析判据（纯 JVM 可测层 + Android 薄壳，照 [UriNames] 分层）。
 *
 * 分工（铁律 11）：本对象**只把外部 intent 解析成一组待导入 uri**，不读字节、不判包身份、
 * 不碰 `mods/rt2`。真正的字节读取与预览/导入判据全在 [SettingsActivity.startModImportPreview]
 * 那条现成链里 —— MainActivity 拿到 [ParsedExternalImport.Accepted] 后只做转发。
 *
 * ## 判据来源（逐条带正证）
 *
 * - 只接 `content://`：`file://` 在 API 24+ 会被 `FileUriExposedException` 卡死
 *   （AndroidManifest.xml:202-204 的更新安装器同款教训：API 24 传 file:// 直接抛）；
 *   [RejectReason.FILE_SCHEME] 明确拒绝，绝不静默崩。
 * - mime 白名单只认两类 zip（`application/zip` / `application/x-zip-compressed`），
 *   与 SAF 契约的 OpenModDocuments 同源（SettingsActivity.kt:6989-6990）。**不声明通配 mime
 *   的默认打开权**（见 AndroidManifest 的 intent-filter），mime 不匹配走明确失败面。
 * - 扩展名 `.zip` 大小写不敏感（与 [ModZip.isZipName] 同口径），挡住「mime 是 zip 但其实是
 *   改名文本」这类不像补丁包的输入。
 * - 多文件取 ClipData（`ACTION_SEND_MULTIPLE`），单文件取 data；两者皆空 =
 *   [RejectReason.EMPTY_DATA]。
 */
internal object ExternalImportIntentParser {

    /** 拒绝原因（结构化枚举；玩家可见文案不在这里内联，落地时经文案表映射）。 */
    enum class RejectReason {
        WRONG_ACTION,    // 非 VIEW / SEND / SEND_MULTIPLE
        EMPTY_DATA,      // 无 data 也无 ClipData
        WRONG_MIME,      // mime 不在 zip 白名单
        FILE_SCHEME,     // file:// —— API 24 FileUriExposed
        WRONG_SCHEME,    // 非 content://（如 http、自定义 scheme）
        WRONG_EXTENSION, // 名字不是 .zip
    }

    /** 解析结果：接受 = 一组 uri；拒绝 = 一条结构化原因（不抛、不内联文案）。 */
    sealed interface ParsedExternalImport {
        data class Accepted(val uris: List<Uri>) : ParsedExternalImport
        data class Rejected(val reason: RejectReason) : ParsedExternalImport
    }

    /** 纯判据的输入：一个候选 uri 的 scheme 与末段名（无 Android 类型，JVM 单测可直构）。 */
    data class UriCandidate(val scheme: String?, val lastName: String?)

    /** zip 的两种 mime（与 OpenModDocuments:6989-6990 的白名单子集同源）。 */
    private val ZIP_MIMES = setOf("application/zip", "application/x-zip-compressed")

    // Android 薄壳与纯判据共用的 action 常量（不 import Intent 进纯层签名）。
    private const val VIEW: String = "android.intent.action.VIEW"
    private const val SEND: String = "android.intent.action.SEND"
    private const val SEND_MULTIPLE: String = "android.intent.action.SEND_MULTIPLE"

    /**
     * Android 薄壳：从 [Intent] 取 action / type / data / ClipData，交给纯判据 [check]。
     *
     * `ACTION_VIEW` / `ACTION_SEND` 单文件取 [Intent.getData]；
     * `ACTION_SEND_MULTIPLE` 走 [Intent.getClipData] 逐项取 uri。两者都取，按判据拒或收。
     */
    fun parse(intent: Intent?): ParsedExternalImport {
        if (intent == null) return ParsedExternalImport.Rejected(RejectReason.EMPTY_DATA)
        val uris = ArrayList<Uri>()
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
        }
        if (uris.isEmpty()) intent.data?.let { uris.add(it) }
        val candidates = uris.map { UriCandidate(it.scheme, it.lastPathSegment) }
        val reject = check(intent.action, intent.type, candidates)
        return if (reject != null) {
            ParsedExternalImport.Rejected(reject)
        } else {
            ParsedExternalImport.Accepted(uris)
        }
    }

    /**
     * 纯判据（无 Android 类调用，JVM 单测直接点名）：给出拒绝原因或 null（= 接受）。
     *
     * @param action 仅接受 VIEW / SEND / SEND_MULTIPLE 三态。
     * @param mime intent 声明的 mime；null / 非 zip 白名单 ⇒ [RejectReason.WRONG_MIME]。
     * @param candidates 候选 uri 的 scheme + 末段名（由薄壳从 Uri 抽出）。
     */
    fun check(action: String?, mime: String?, candidates: List<UriCandidate>): RejectReason? {
        // 单出口（detekt ReturnCount ≤ 2）：先按优先级算第一个拒绝原因，末尾只返回一次。
        var reject: RejectReason? = when {
            action != VIEW && action != SEND && action != SEND_MULTIPLE -> RejectReason.WRONG_ACTION
            candidates.isEmpty() -> RejectReason.EMPTY_DATA
            mime == null || mime !in ZIP_MIMES -> RejectReason.WRONG_MIME
            else -> null
        }
        if (reject == null) {
            for (candidate in candidates) {
                reject = rejectCandidate(candidate)
                if (reject != null) break
            }
        }
        return reject
    }

    /** 单个候选 uri 的 scheme / 扩展名判据（从 [check] 抽出，保持其圈复杂度在闸内）。 */
    private fun rejectCandidate(candidate: UriCandidate): RejectReason? = when {
        candidate.scheme.equals("file", ignoreCase = true) -> RejectReason.FILE_SCHEME
        !candidate.scheme.equals("content", ignoreCase = true) -> RejectReason.WRONG_SCHEME
        candidate.lastName == null || !candidate.lastName.endsWith(".zip", ignoreCase = true) ->
            RejectReason.WRONG_EXTENSION
        else -> null
    }
}
