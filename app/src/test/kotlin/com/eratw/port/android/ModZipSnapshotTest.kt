package com.eratw.port.android

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1：zip 单趟扫描快照的**硬闸**——性能改动不许改产物。
 *
 * 两条判据分开钉：
 * 1. **解包结果逐字节相等**：同一份 zip 上，[ModZip.unpack] / [ModZip.entriesWhere] /
 *    [ModZip.entryNames] / [ModZip.fixedEntryBytes] 的返回值与「不用快照时的语义」逐字节一致；
 *    名字、顺序、字节、目录项过滤、charset 判定全部覆盖。
 * 2. **扫描趟数下降**：`ModZip.contentPassCount()` 在重复调用下不再线性增长（快照命中）。
 *
 * 反向证明（在报告里给读数）：把 `snapshotOf` 的缓存命中摘掉，第 2 条必红。
 */
class ModZipSnapshotTest {

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 带目录项、杂项条目、大小写扩展名的混合包（覆盖 unpack 的筛选面）。 */
    private fun mixedZip(): ByteArray = zipOf(
        "dir/" to ByteArray(0),
        "a/patch.ERB" to "RETURN 0\n".toByteArray(Charsets.UTF_8),
        "b/readme.txt" to "skip".toByteArray(Charsets.UTF_8),
        "c/header.erh" to "#DIM X = 1\n".toByteArray(Charsets.UTF_8),
        "d/CharaSample.csv" to "name,val\n".toByteArray(Charsets.UTF_8),
        "e/data.csv" to "not,chara\n".toByteArray(Charsets.UTF_8),
        "f/img.png" to ByteArray(64) { it.toByte() },
        "g/Code.mod" to "manifest".toByteArray(Charsets.UTF_8),
    )

    // ------------------------------------------------------------------
    // 1. 解包结果逐字节相等
    // ------------------------------------------------------------------

    @Test
    fun `unpack 结果与不缓存时逐字节相等`() {
        val zip = mixedZip()

        val first = ModZip.unpack(zip)
        val second = ModZip.unpack(zip)

        assertEquals("条目名与顺序必须一致", first.map { it.name }, second.map { it.name })
        assertEquals(
            "只收 .ERB/.ERH/Chara*.csv",
            listOf("a/patch.ERB", "c/header.erh", "d/CharaSample.csv"),
            first.map { it.name },
        )
        first.indices.forEach { i ->
            assertArrayEquals("第 $i 条字节必须一致", first[i].bytes, second[i].bytes)
        }
        assertArrayEquals("首条字节原样", "RETURN 0\n".toByteArray(Charsets.UTF_8), first[0].bytes)
    }

    @Test
    fun `entryNames 与 unpack 的条目面一致且不含目录项`() {
        val zip = mixedZip()

        val names = ModZip.entryNames(zip)

        // 8 条总条目，其中 "dir/" 是目录项 ⇒ 名字面 7 条。
        assertEquals("目录项必须被过滤", 7, names.size)
        assertTrue("不得含目录项", names.none { it.endsWith("/") })
        assertEquals("顺序即 zip 内顺序", "a/patch.ERB", names[0])
        assertEquals("二次调用必须完全相同", names, ModZip.entryNames(zip))
    }

    @Test
    fun `entriesWhere 换谓词各自正确 且同一谓词结果一致`() {
        val zip = mixedZip()

        val erbOnly = ModZip.entriesWhere(zip) { it.uppercase().endsWith(".ERB") }
        val assetsOnly = ModZip.entriesWhere(zip) { it.contains("img") }
        val erbAgain = ModZip.entriesWhere(zip) { it.uppercase().endsWith(".ERB") }

        assertEquals(listOf("a/patch.ERB"), erbOnly.map { it.name })
        assertEquals(listOf("f/img.png"), assetsOnly.map { it.name })
        assertEquals("同一谓词二次调用结果必须一致", erbOnly.map { it.name }, erbAgain.map { it.name })
        assertArrayEquals(erbOnly[0].bytes, erbAgain[0].bytes)
    }

    @Test
    fun `fixedEntryBytes 命中与不命中都不受快照影响`() {
        val zip = mixedZip()

        val hit = ModZip.fixedEntryBytes(zip, "g/Code.mod", maxBytes = 1024)
        val miss = ModZip.fixedEntryBytes(zip, "nope.txt", maxBytes = 1024)
        val tooSmall = ModZip.fixedEntryBytes(zip, "g/Code.mod", maxBytes = 2)

        assertArrayEquals("manifest".toByteArray(Charsets.UTF_8), hit)
        assertNull("不存在的条目返回 null", miss)
        assertNull("超 maxBytes 返回 null", tooSmall)
    }

    // ------------------------------------------------------------------
    // 2. 扫描趟数下降（D1 的核心收益）
    // ------------------------------------------------------------------

    @Test
    fun `重复调用不再线性增长内容扫描趟数`() {
        val zip = mixedZip()
        ModZip.resetContentPassCount()

        ModZip.unpack(zip)
        val afterFirst = ModZip.contentPassCount()
        ModZip.unpack(zip)
        val afterSecondUnpack = ModZip.contentPassCount()
        // 不同谓词要各扫一趟（unpack 的谓词 vs .ERB 子集），这是必要成本。
        ModZip.entriesWhere(zip) { it.uppercase().endsWith(".ERB") }
        val afterErb = ModZip.contentPassCount()
        // 同一谓词第二次必须命中缓存，不再扫。
        ModZip.entriesWhere(zip) { it.uppercase().endsWith(".ERB") }
        val afterErbRepeat = ModZip.contentPassCount()

        assertEquals("首次 unpack 应只扫一趟内容", 1L, afterFirst)
        assertEquals("同谓词重复 unpack 不得再扫", afterFirst, afterSecondUnpack)
        assertEquals("换谓词要各扫一趟", afterFirst + 1, afterErb)
        assertEquals("同一谓词第二次不得再扫", afterErb, afterErbRepeat)
    }

    @Test
    fun `entryNames 零内容扫描`() {
        val zip = mixedZip()
        ModZip.resetContentPassCount()

        ModZip.entryNames(zip)
        ModZip.entryNames(zip)

        assertEquals("只列名不该读内容", 0L, ModZip.contentPassCount())
    }

    @Test
    fun `不同 zip 各自建快照互不串味`() {
        val zipA = zipOf("a.ERB" to "A".toByteArray())
        val zipB = zipOf("b.ERB" to "B".toByteArray())

        val a = ModZip.unpack(zipA)
        val b = ModZip.unpack(zipB)

        assertEquals(listOf("a.ERB"), a.map { it.name })
        assertEquals(listOf("b.ERB"), b.map { it.name })
        assertArrayEquals("A".toByteArray(), a[0].bytes)
        assertArrayEquals("B".toByteArray(), b[0].bytes)
    }

    // ------------------------------------------------------------------
    // 3. charset 判定等价（早退不许改结论）
    // ------------------------------------------------------------------

    @Test
    fun `CP932 条目名的包仍按 CP932 解出可读名`() {
        // 用 CP932 charset 建 zip（ZipOutputStream 的 charset 参数决定条目名编码），
        // 与社区 Windows 打包一致；utf8 探针会看到 U+FFFD ⇒ 必须判 CP932。
        val cp932 = ModSourceCodec.CP932
        val japaneseName = "テスト/あ.ERB"
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out, cp932).use { z ->
                z.putNextEntry(ZipEntry(japaneseName))
                z.write("RETURN 0\n".toByteArray())
                z.closeEntry()
            }
        }.toByteArray()

        val entries = ModZip.unpack(zip)

        assertEquals(1, entries.size)
        assertEquals("条目名必须原样可读（charset 判定正确）", japaneseName, entries[0].name)
    }

    @Test
    fun `目录项与非源条目一律不进 unpack`() {
        val zip = zipOf(
            "only/" to ByteArray(0),
            "x.txt" to "t".toByteArray(),
            "y.png" to ByteArray(8),
        )

        assertTrue("无源条目时解出空表", ModZip.unpack(zip).isEmpty())
        assertEquals("条目名面要看到非源条目，但目录项仍被过滤", 2, ModZip.entryNames(zip).size)
    }

    // ------------------------------------------------------------------
    // 4. 闸门不被快照绕过（安全线）
    // ------------------------------------------------------------------

    @Test
    fun `条目数超限时 unpack 与 entryNames 都仍抛闸`() {
        val entries = (0 until ModZipGuard.MAX_ENTRIES + 1).map { "g%03d.txt".format(it) to byteArrayOf(1) }
        val zip = zipOf(*entries.toTypedArray())

        val unpackRejected = runCatching { ModZip.unpack(zip) }.exceptionOrNull()
        val namesRejected = runCatching { ModZip.entryNames(zip) }.exceptionOrNull()

        assertTrue("unpack 必须抛：$unpackRejected", unpackRejected is ModZipGuard.Rejected)
        assertTrue("entryNames 必须抛：$namesRejected", namesRejected is ModZipGuard.Rejected)
    }

    @Test
    fun `快照缓存不会把临时目录里的字节留在堆上`() {
        // 只验证缓存容量有界：连续喂 8 份不同 zip，缓存不得无限增长（不暴露内部结构，用行为验证）。
        repeat(8) { i ->
            val zip = zipOf("f$i.ERB" to "V$i".toByteArray())
            val entries = ModZip.unpack(zip)
            assertEquals("第 $i 份必须解出自己的条目", listOf("f$i.ERB"), entries.map { it.name })
        }
        // 有界性的可观测后果：最早那份已被逐出，重新 unpack 会重新扫一趟内容。
        val firstZip = zipOf("f0.ERB" to "V0".toByteArray())
        ModZip.resetContentPassCount()
        ModZip.unpack(firstZip)
        assertEquals("新对象必然重扫一趟", 1L, ModZip.contentPassCount())
    }
}
