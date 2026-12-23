package com.eratw.port.buildlogic

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安卓出厂校准纯函数的契约（随包 `emuera.config` 的移动默认改写）。
 *
 * 钉的都是「校准只在认识的键上生效」这条底线：
 * 1. 命中键只改值，行序与其余行（注释/空行/未知键）逐字保留；
 * 2. 表里有而文件没有的键追加到文末；
 * 3. CRLF / BOM 逐字保留（ConfigFileStore 的 BOM 纪律）；
 * 4. 幂等：同表再跑一遍 = 原文（staging 重跑不会越改越偏）；
 * 5. 读盘编码：严格 UTF-8 优先、失败回落 CP932（windows-31j）；cp932 输入被校准时
 *    转写为 UTF-8 且日文键逐字保留、无 U+FFFD；无需改写时原字节**一个都不动**。
 *
 * 第 5 条是 lane-11b「emuera.config 编码损坏」的根因钉：旧实现 `readText(Charsets.UTF_8)`
 * 用 REPLACE 语义把 cp932 日文键换成 U+FFFD 后仍当合法 UTF-8 写回（eraAkumaMaid：2843 B
 * → 4871 B / 992 个 U+FFFD），运行期严格 UTF-8 解码随后「成功」，不再回落 shift_jis。
 */
class FactoryCalibrationTest {

    /** PC 语料随包那份的关键片段形状（按 4.980 语料根的行风格；含 :31 的 15000）。 */
    private val corpusLike = listOf(
        "　MUTYU Thou",
        "",
        "WINDOW WIDTH:1800",
        "WINDOW HEIGHT:973",
        "PRINTCを並べる数:5",
        "ITEMS PER LINE FOR PRINTC:5",
        "FONT SIZE:18",
        "LINE HEIGHT:18",
        "MILLISECONDS FOR INFINITE LOOP WARNING:15000",
        "; 注释行",
    ).joinToString("\n")

    /**
     * 日文 Windows 另存的配置（eraAkumaMaid 实测形态，CRLF）：全部日语键、cp932 字节，
     * 严格 UTF-8 必失败 —— 旧实现就是在这里把 992 个字节换成了 U+FFFD。
     */
    private val cp932Config = listOf(
        "大文字小文字の違いを無視する:YES",
        "ウィンドウ幅:1200",
        "PRINTCを並べる数:5",
        "フォント名:ＭＳ ゴシック",
        "無限ループ警告までのミリ秒数:5000",
        "内部で使用する東アジア言語:JAPANESE",
        "",
    ).joinToString("\r\n")

    private val CP932: Charset = Charset.forName("windows-31j")

    /** 严格解码探针（CP932 用）；解不开返回 null —— 断言「回落是不是真回落」靠它。 */
    private fun strictDecode(bytes: ByteArray, charset: Charset = Charsets.UTF_8): String? =
        runCatching {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()

    @Test
    fun `命中键只改值其余行逐字保留`() {
        val (text, applied) = applyFactoryCalibration(
            corpusLike,
            mapOf("ITEMS PER LINE FOR PRINTC" to "4"),
        )
        assertEquals(
            corpusLike.replace("ITEMS PER LINE FOR PRINTC:5", "ITEMS PER LINE FOR PRINTC:4"),
            text,
        )
        assertEquals(listOf("ITEMS PER LINE FOR PRINTC=4"), applied)
    }

    @Test
    fun `幂等 同表再跑一遍原文不变`() {
        val (first, _) = applyFactoryCalibration(
            corpusLike,
            mapOf("ITEMS PER LINE FOR PRINTC" to "4"),
        )
        val (second, applied) = applyFactoryCalibration(
            first,
            mapOf("ITEMS PER LINE FOR PRINTC" to "4"),
        )
        assertEquals(first, second)
        assertEquals(listOf("ITEMS PER LINE FOR PRINTC=4"), applied)
    }

    @Test
    fun `表里有而文件没有的键追加到文末`() {
        val (text, applied) = applyFactoryCalibration(
            "WINDOW WIDTH:1800\n",
            mapOf(
                "WINDOW WIDTH" to "1800",
                "LINE HEIGHT" to "20",
            ),
        )
        assertEquals("WINDOW WIDTH:1800\nLINE HEIGHT:20\n", text)
        assertEquals(
            listOf("WINDOW WIDTH=1800", "LINE HEIGHT=20"),
            applied,
        )
    }

    @Test
    fun `键匹配不分大小写`() {
        val (text, applied) = applyFactoryCalibration(
            "items per line for printc:5\n",
            mapOf("ITEMS PER LINE FOR PRINTC" to "4"),
        )
        assertEquals("items per line for printc:4\n", text)
        assertEquals(listOf("ITEMS PER LINE FOR PRINTC=4"), applied)
    }

    @Test
    fun `CRLF 行尾逐行保留`() {
        val crlf = corpusLike.replace("\n", "\r\n")
        val (text, applied) = applyFactoryCalibration(
            crlf,
            mapOf("ITEMS PER LINE FOR PRINTC" to "4", "LINE HEIGHT" to "20"),
        )
        assertTrue("改写后的行尾仍要是 CRLF", text.contains("ITEMS PER LINE FOR PRINTC:4\r\n"))
        assertTrue("就地改写的行尾也按 CRLF", text.contains("LINE HEIGHT:20\r\n"))
        assertEquals(
            crlf
                .replace("ITEMS PER LINE FOR PRINTC:5", "ITEMS PER LINE FOR PRINTC:4")
                .replace("LINE HEIGHT:18", "LINE HEIGHT:20"),
            text,
        )
        assertEquals(
            listOf("ITEMS PER LINE FOR PRINTC=4", "LINE HEIGHT=20"),
            applied,
        )
    }

    @Test
    fun `BOM 原样保留`() {
        val bom = "\uFEFF" + corpusLike
        val (text, _) = applyFactoryCalibration(
            bom,
            mapOf("ITEMS PER LINE FOR PRINTC" to "4"),
        )
        assertTrue("BOM 必须还在文首", text.startsWith("\uFEFF"))
        assertEquals(
            bom.replace("ITEMS PER LINE FOR PRINTC:5", "ITEMS PER LINE FOR PRINTC:4"),
            text,
        )
    }

    @Test
    fun `空表是原样返回`() {
        val (text, applied) = applyFactoryCalibration(corpusLike, emptyMap())
        assertEquals(corpusLike, text)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `出厂表确实把 PRINTC 每行项目数校到 4`() {
        // 表就是群友征集结果的落点：这条钉住 PRINTC 条目，回填字高/行高时一并扩。
        assertTrue(ANDROID_FACTORY_CALIBRATION.isNotEmpty())
        assertEquals("4", ANDROID_FACTORY_CALIBRATION["ITEMS PER LINE FOR PRINTC"])
    }

    /**
     * 2026-11-12 根因钉：4.980 语料 `emuera.config:31` 显式写着 15000，平台覆盖层
     * 「只填空、不改写」永远够不到它（线上实际阈值因此是 15 s）。构建期校准必须把随包
     * 资产改成 360000，新装/重装才真正生效。
     */
    @Test
    fun `出厂表把语料显式的 15000 校到 360000`() {
        assertEquals(
            "阈值随包校准 = 6 分钟",
            "360000",
            ANDROID_FACTORY_CALIBRATION["MILLISECONDS FOR INFINITE LOOP WARNING"],
        )
        val (text, applied) = applyFactoryCalibration(corpusLike, ANDROID_FACTORY_CALIBRATION)
        assertEquals(
            corpusLike
                .replace("ITEMS PER LINE FOR PRINTC:5", "ITEMS PER LINE FOR PRINTC:4")
                .replace(
                    "MILLISECONDS FOR INFINITE LOOP WARNING:15000",
                    "MILLISECONDS FOR INFINITE LOOP WARNING:360000",
                ),
            text,
        )
        assertEquals(
            listOf(
                "ITEMS PER LINE FOR PRINTC=4",
                "MILLISECONDS FOR INFINITE LOOP WARNING=360000",
            ),
            applied,
        )
    }

    // ---- lane-13：配置读盘编码（严格 UTF-8 → CP932 回落；校准时写回 UTF-8）----

    @Test
    fun `cp932 配置按 CP932 回落解码，日文键逐字保留且无 U+FFFD`() {
        val bytes = cp932Config.toByteArray(CP932)
        assertNull("夹具前提：这份字节严格 UTF-8 必须解不开", strictDecode(bytes))
        val decoded = requireNotNull(decodeConfigText(bytes)) { "cp932 夹具必须能回落到 windows-31j" }
        assertEquals("windows-31j", decoded.charset.name())
        assertEquals(cp932Config, decoded.text)
        assertTrue("日文键不许出现替换符", decoded.text.none { it == '\uFFFD' })
    }

    @Test
    fun `cp932 配置校准仍生效并转写为 UTF-8，日文键逐字保留`() {
        val bytes = cp932Config.toByteArray(CP932)
        val r = calibrateStagedConfig(bytes, ANDROID_FACTORY_CALIBRATION)
        assertEquals("windows-31j", r.sourceCharset?.name())
        assertEquals(
            listOf("ITEMS PER LINE FOR PRINTC=4", "MILLISECONDS FOR INFINITE LOOP WARNING=360000"),
            r.applied,
        )
        val out = requireNotNull(r.writeBytes) { "表里有而文件没有的键 ⇒ 必须触发追加改写" }
        // 写回件必须是**合法 UTF-8**（不是 cp932）：运行期严格 UTF-8 解码要一次成功。
        val text = requireNotNull(strictDecode(out)) { "写回件必须能严格按 UTF-8 解码" }
        assertEquals(
            cp932Config +
                "ITEMS PER LINE FOR PRINTC:4\r\n" +
                "MILLISECONDS FOR INFINITE LOOP WARNING:360000\r\n",
            text,
        )
        assertTrue("日文键逐字保留", text.contains("大文字小文字の違いを無視する:YES"))
        assertTrue("日文键逐字保留（全角/半角混在行）", text.contains("フォント名:ＭＳ ゴシック"))
        assertTrue("写回件不许有替换符", text.none { it == '\uFFFD' })
    }

    @Test
    fun `cp932 配置无需校准时零改写，不制造编码漂移`() {
        val bytes = cp932Config.toByteArray(CP932)
        val r = calibrateStagedConfig(bytes, emptyMap())
        assertNull("无需改写时不许写盘", r.writeBytes)
        assertEquals("windows-31j", r.sourceCharset?.name())
        assertTrue(r.applied.isEmpty())
    }

    @Test
    fun `UTF-8 BOM 配置行为不变 BOM 保留且校准照旧`() {
        val bom = "\uFEFF" + corpusLike
        val r = calibrateStagedConfig(bom.toByteArray(Charsets.UTF_8), ANDROID_FACTORY_CALIBRATION)
        assertEquals("UTF-8", r.sourceCharset?.name())
        val out = requireNotNull(r.writeBytes)
        assertEquals(
            bom
                .replace("ITEMS PER LINE FOR PRINTC:5", "ITEMS PER LINE FOR PRINTC:4")
                .replace(
                    "MILLISECONDS FOR INFINITE LOOP WARNING:15000",
                    "MILLISECONDS FOR INFINITE LOOP WARNING:360000",
                ),
            String(out, Charsets.UTF_8),
        )
        assertEquals(
            listOf("ITEMS PER LINE FOR PRINTC=4", "MILLISECONDS FOR INFINITE LOOP WARNING=360000"),
            r.applied,
        )
    }

    @Test
    fun `已在校准值的配置零改写，原字节不动`() {
        val already = "ITEMS PER LINE FOR PRINTC:4\r\nMILLISECONDS FOR INFINITE LOOP WARNING:360000\r\n"
        val r = calibrateStagedConfig(already.toByteArray(Charsets.UTF_8), ANDROID_FACTORY_CALIBRATION)
        assertNull("UTF-8 输入无需校准 ⇒ 不许重写（不制造编码漂移）", r.writeBytes)
        assertEquals("UTF-8", r.sourceCharset?.name())
        assertEquals(2, r.applied.size)
    }

    @Test
    fun `UTF-8 与 CP932 都解不开时保持原字节并告警`() {
        assertNull("0xFF 在两种编码里都是非法字节", strictDecode(byteArrayOf(0xFF.toByte())))
        val r = calibrateStagedConfig(byteArrayOf(0xFF.toByte()), ANDROID_FACTORY_CALIBRATION)
        assertNull("两种编码都解不开 ⇒ 不写盘", r.writeBytes)
        assertNull("sourceCharset 为 null 是调用侧告警跳过的判据", r.sourceCharset)
        assertTrue(r.applied.isEmpty())
    }

    @Test
    fun `每游戏默认字号行高缺省关闭且按原文标签校准`() {
        val file = File.createTempFile("emuera-profile-font", ".config")
        try {
            file.writeBytes(
                ("フォント名:ＭＳ ゴシック\nフォントサイズ:18\n一行の高さ:18\n").toByteArray(Charsets.UTF_8),
            )
            assertTrue(
                "两个参数都是 0 = 功能关闭，不得产出任何校准项",
                profileFontCalibrationTable(file, 0, 0).isEmpty(),
            )
            val table = profileFontCalibrationTable(file, 22, 22)
            assertEquals(mapOf("フォントサイズ" to "22", "一行の高さ" to "22"), table)
            val calibrated = calibrateStagedConfig(
                file.readBytes(),
                ANDROID_FACTORY_CALIBRATION + table,
            )
            assertTrue("字体校准项必须进入 applied", calibrated.applied.any { it.startsWith("フォントサイズ=") })
            assertTrue("行高校准项必须进入 applied", calibrated.applied.any { it.startsWith("一行の高さ=") })
            val written = calibrated.writeBytes?.toString(Charsets.UTF_8)
                ?: error("22/22 必须触发配置改写")
            assertTrue(written.contains("フォントサイズ:22"))
            assertTrue(written.contains("一行の高さ:22"))
            assertTrue("英日两套同义键只改原文已有的那个", !written.contains("FONT SIZE:"))
            assertTrue("英日两套同义键只改原文已有的那个", !written.contains("LINE HEIGHT:"))

            file.writeBytes("FONT SIZE:18\nLINE HEIGHT:19\n".toByteArray(Charsets.UTF_8))
            assertEquals(
                mapOf("FONT SIZE" to "22", "LINE HEIGHT" to "22"),
                profileFontCalibrationTable(file, 22, 22),
            )
        } finally {
            file.delete()
        }
    }
}
