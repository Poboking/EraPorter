package com.eratw.port.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B3 外部 intent 解析判据（纯 JVM，不碰 Android 类 / 不需 Robolectric）。
 *
 * 覆盖：单文件 zip（ACTION_VIEW / ACTION_SEND）、多文件（ACTION_SEND_MULTIPLE）、非 zip、
 * file://、空 data —— 阿尼要求的五种；另加拒绝全集、扩展名大小写不敏感。
 *
 * 反向证明：把 mime 白名单拦从 [ExternalImportIntentParser.check] 摘掉，
 * `非 zip_mime 必拒` 与 `五形态` 里相关用例必须变红。
 */
class ExternalImportIntentParserTest {

    private fun content(name: String) = ExternalImportIntentParser.UriCandidate("content", name)

    @Test
    fun `单文件zip——ACTION_VIEW 的 content uri 接受`() {
        assertNull(
            "VIEW + 单 zip 必须接受",
            ExternalImportIntentParser.check(VIEW, ZIP_MIME, listOf(content("补丁.zip"))),
        )
    }

    @Test
    fun `单文件zip——ACTION_SEND 的 content uri 接受`() {
        assertNull(
            "SEND + 单 zip 必须接受",
            ExternalImportIntentParser.check(SEND, ZIP_MIME, listOf(content("patch.ZIP"))),
        )
    }

    @Test
    fun `多文件——ACTION_SEND_MULTIPLE 全 zip 接受 含一个非zip即拒`() {
        assertNull(
            "SEND_MULTIPLE + 全 zip 必须接受",
            ExternalImportIntentParser.check(SEND_MULTIPLE, ZIP_MIME, listOf(content("a.zip"), content("b.Zip"))),
        )
        assertEquals(
            "多文件里混一个非 zip 必须拒（反向证明：逐项都过闸）",
            ExternalImportIntentParser.RejectReason.WRONG_EXTENSION,
            ExternalImportIntentParser.check(SEND_MULTIPLE, ZIP_MIME, listOf(content("a.zip"), content("b.txt"))),
        )
    }

    @Test
    fun `非zip——mime 或扩展名不匹配分别给明确拒绝原因`() {
        assertEquals(
            "非 zip mime 必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_MIME,
            ExternalImportIntentParser.check(VIEW, "text/plain", listOf(content("patch.zip"))),
        )
        assertEquals(
            "mime 是 zip 但扩展名是 txt 必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_EXTENSION,
            ExternalImportIntentParser.check(VIEW, ZIP_MIME, listOf(content("readme.txt"))),
        )
        assertEquals(
            "mime 未声明必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_MIME,
            ExternalImportIntentParser.check(VIEW, null, listOf(content("patch.zip"))),
        )
    }

    @Test
    fun `file scheme——API24 FileUriExposed 风险 必须明确拒绝`() {
        assertEquals(
            "file:// 必须单独判为 FILE_SCHEME，不能静默当 content 处理",
            ExternalImportIntentParser.RejectReason.FILE_SCHEME,
            ExternalImportIntentParser.check(
                VIEW, ZIP_MIME,
                listOf(ExternalImportIntentParser.UriCandidate("file", "/sdcard/patch.zip")),
            ),
        )
        // 大小写不敏感（scheme 规范小写，但防守形态）。
        assertEquals(
            "FILE:// 也应拒",
            ExternalImportIntentParser.RejectReason.FILE_SCHEME,
            ExternalImportIntentParser.check(
                VIEW, ZIP_MIME,
                listOf(ExternalImportIntentParser.UriCandidate("FILE", "/sdcard/patch.zip")),
            ),
        )
    }

    @Test
    fun `空data——无 uri 或空 action 都拒绝`() {
        assertEquals(
            "data 与 ClipData 皆空必须拒",
            ExternalImportIntentParser.RejectReason.EMPTY_DATA,
            ExternalImportIntentParser.check(VIEW, ZIP_MIME, emptyList()),
        )
        assertEquals(
            "非 VIEW/SEND 三态的 action 必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_ACTION,
            ExternalImportIntentParser.check("android.intent.action.MAIN", ZIP_MIME, listOf(content("a.zip"))),
        )
    }

    @Test
    fun `其他scheme——http 与自定义 scheme 明确拒绝`() {
        assertEquals(
            "http scheme 必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_SCHEME,
            ExternalImportIntentParser.check(
                VIEW, ZIP_MIME,
                listOf(ExternalImportIntentParser.UriCandidate("http", "patch.zip")),
            ),
        )
        assertEquals(
            "末段名为空（uri 以斜杠收尾）必须拒",
            ExternalImportIntentParser.RejectReason.WRONG_EXTENSION,
            ExternalImportIntentParser.check(
                VIEW, ZIP_MIME,
                listOf(ExternalImportIntentParser.UriCandidate("content", null)),
            ),
        )
    }

    private companion object {
        const val VIEW = "android.intent.action.VIEW"
        const val SEND = "android.intent.action.SEND"
        const val SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"
        const val ZIP_MIME = "application/zip"
    }
}
