package com.eratw.port.android

import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ModuleDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * C2 依赖声明链的出口判据（`eratw-pack.json` 的 `requires` + 市场 `pack.json` 的 `requires`）：
 *
 * 1. **单一边界解析**：条目必须是 `<pkgId>` 或 `<pkgId>@[<min>,<max>]`，解析权威 =
 *    [ModuleDescriptor.parseRequiresConstraint]（与 `ModuleLinkOrder` 同一处），本 lane 不另造语法；
 * 2. **装前体检**：缺前置包 ⇒ 点名缺失包并给出拒绝文案；依赖在场 ⇒ 放行；
 * 3. **自身不算在场**：requires 指向自己时盘上同 id 旧包不能把它算成已满足（链接期依赖环同口径）；
 * 4. **预览同判据**：预览阶段就点名缺失前置并说明导入会被拒（B4「预览 == 导入」在这条闸上不留洞）。
 *
 * 全部纯 JVM：内存 zip + 临时 rt2 目录，不碰 Android 类。
 */
class ModImportRequiresTest {

    /** 一份自述包名与包内资源前缀一致（`demo`/`demo.assets/`）的可信元数据。 */
    private fun metaJson(requires: String): ByteArray =
        """{"schema":1,"packageId":"demo","version":"1.0","resources":"demo","requires":$requires}"""
            .toByteArray()

    @Test
    fun `requires 按声明序解析且同包名去重`() {
        val meta = parsePackMeta(metaJson("""["eratw.a", "eratw.b@[1.0,2.0]", "eratw.a"]"""))
        assertNull("合法声明不得判非法：${meta.requiresProblem}", meta.requiresProblem)
        assertEquals(listOf("eratw.a", "eratw.b@[1.0,2.0]"), meta.requires)
    }

    @Test
    fun `requires 语法非法 —— 点名原条目并拒绝，不回落成空依赖`() {
        val meta = parsePackMeta(metaJson("""["eratw.a@[2.0,1.0]"]"""))
        assertEquals("必须是 REQUIRES 未采信原因", PackMetaIgnore.REQUIRES, meta.ignored)
        assertTrue(
            "必须点名非法条目：${meta.requiresProblem}",
            meta.requiresProblem?.contains("2.0,1.0") == true,
        )
        assertTrue("非法声明下不得交出依赖表（否则静默放行）", meta.requires.isEmpty())
    }

    @Test
    fun `缺依赖 —— 装前体检点名缺失包；依赖在场即放行`() {
        val tmp = tempDir()
        val rt2 = File(File(tmp, "mods"), "rt2").apply { mkdirs() }
        val meta = parsePackMeta(metaJson("""["eratw.dep@[1.0,2.0]"]"""))

        val missing = requiresFailureMessage(meta, rt2, "kojo-self", ModImportCopy.ZH)
        assertTrue("缺依赖必须给出拒绝文案：$missing", missing != null && missing.contains("eratw.dep"))
        assertTrue("必须说清没有落盘：$missing", missing!!.contains("没有落盘"))

        File(rt2, "eratw.dep.manifest")
            .writeBytes(ManifestCodec.encode(ModuleDescriptor(packageId = "eratw.dep", version = "1.5")))
        assertNull("依赖在场时不得拒装", requiresFailureMessage(meta, rt2, "kojo-self", ModImportCopy.ZH))
    }

    @Test
    fun `自身不算在场 —— requires 指向自己仍判缺（链接期依赖环同口径）`() {
        val tmp = tempDir()
        val rt2 = File(File(tmp, "mods"), "rt2").apply { mkdirs() }
        // 盘上已有一份同 id 旧包：重装时它不能把自己算成「已满足」。
        File(rt2, "kojo-self.manifest").writeBytes(ManifestCodec.encode(ModuleDescriptor(packageId = "kojo-self")))
        val meta = parsePackMeta(metaJson("""["kojo-self"]"""))
        val message = requiresFailureMessage(meta, rt2, "kojo-self", ModImportCopy.ZH)
        assertTrue("自身不得算在场：$message", message != null && message.contains("kojo-self"))
    }

    @Test
    fun `预览阶段即点名缺失前置并说明导入会被拒`() {
        val tmp = tempDir()
        val rt2 = File(File(tmp, "mods"), "rt2").apply { mkdirs() }
        val zip = zipOf(
            "eratw-pack.json" to metaJson("""["eratw.dep"]"""),
            "DEMO.ERB" to "RETURN 0\n".toByteArray(),
            "demo.assets/a.png" to ByteArray(8) { 1 },
        )
        val ready = ModImportPreview.compute(listOf(PickedModFile("demo.zip", zip)), rt2) as? Preview.Ready
            ?: throw AssertionError("预览应可用")
        val lines = ModImportPreview.previewLines(ready, ModImportCopy.ZH)
        val line = lines.firstOrNull { it.contains("eratw.dep") }
            ?: throw AssertionError("预览必须点名缺失前置：$lines")
        assertTrue("必须说清导入会被拒：$line", line.contains("导入会被拒绝"))
    }
}

private fun tempDir(): File = Files.createTempDirectory("eratw-requires").toFile()

private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, bytes) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}
