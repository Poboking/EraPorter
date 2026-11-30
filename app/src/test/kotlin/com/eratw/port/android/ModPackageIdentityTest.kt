package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.proc.FuncMeta
import com.eratw.port.platform.storage.ModStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * C1 包身份去重判据（组长裁定：**只做身份去重，不做「保留上一版」**）。
 *
 * 现象（任务书 B-1）：包身份 = 排序后源文件名集合的 sha256 ⇒ ① 作者改一个源文件名就派生出
 * 第二个包（旧包残留、同一口上包两份身份/两段 storage）；② 两个不同作者包提供同名源时
 * `mods/` 扁平目录互相覆盖，先前那个包的重编会拿别人的源编译。
 *
 * 新语义：作者自述包名（`eratw-pack.json` 的 `packageId`）经 `<身份>.packid` 台账参与身份
 * 解析（[ModPackageIdentity.resolve]）——命中即**落回原盘上身份**；同名源跨包一律整包拒导。
 * 本类三条硬判据与组长的三条验收口径一一对应：
 * 1. 同一 packageId 重导不得产生第二份身份（改名那一路）；
 * 2. 重装复用同一身份与同一 storage 段（盘上只有一份产物、`.sources` 原地替换）；
 * 3. 既有「首次安装 / 重装 / 版本变更」三态读数不回退。
 * 另加两条反向面：跨包同名源整包拒导且盘上零改动；无 `pack.json` 的老包行为逐字不变。
 */
class ModPackageIdentityTest {

    // ------------------------------------------------------------------ 夹具（与既有导入链测试同款）

    private fun miniMetadata(): BootMetadata {
        val names = listOf("A_ONE", "A_TWO", "A_SUM")
        return BootMetadata(
            functions = names.mapIndexed { i, name ->
                FuncMeta(
                    index = i,
                    key = name,
                    name = name,
                    isMethod = name == "A_SUM",
                    argIntCount = if (name == "A_TWO") 1 else 0,
                    argStrCount = 0,
                    returnsStr = false,
                    defIndex = i,
                    position = "mini.ERB:${i + 1}",
                )
            },
            methodTypes = mapOf("A_SUM" to BootMetadata.MethodType.INT),
        )
    }

    private fun controllerIn(tmp: File): ModImportController = ModImportController(
        modStore = ModStore(File(tmp, "mods")),
        baseSource = {
            BaseCompileContext(
                miniMetadata(),
                PatchCompiler.BaseCounts(4000, 3, 100, 10, 5, 20),
                BASE_SHA,
                csvDir = null,
            )
        },
        gameRoot = tmp,
    )

    private fun tempDir(): File = Files.createTempDirectory("eratw-c1-identity").toFile()

    private fun rt2Of(tmp: File): File = File(File(tmp, "mods"), "rt2")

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

    /** 一个带作者自述包名的口上包 zip：`eratw-pack.json` + 若干 ERB 源。 */
    private fun authorZip(declaredId: String, version: String, vararg sources: Pair<String, String>): ByteArray {
        val entries = ArrayList<Pair<String, ByteArray>>(sources.size + 1)
        entries += PACK_META_ENTRY to packMetaJson(declaredId, version)
        for ((name, text) in sources) entries += name to text.toByteArray(Charsets.UTF_8)
        return zipOf(*entries.toTypedArray())
    }

    private fun packMetaJson(declaredId: String, version: String): ByteArray =
        "{\"schema\":1,\"packageId\":\"$declaredId\",\"version\":\"$version\"}".toByteArray(Charsets.UTF_8)

    private fun erb(entry: String): String = "@$entry\nCALL A_ONE(3)\nRETURN 0\n"

    private fun imported(outcome: ModImportOutcome): ImportedPatchDetail =
        (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("应导入成功，实为 $outcome")

    private fun failedOf(outcome: ModImportOutcome): ModImportOutcome.Failed =
        outcome as? ModImportOutcome.Failed ?: throw AssertionError("应整包拒导，实为 $outcome")

    private fun idsOnDisk(rt2: File, suffix: String): List<String> =
        rt2.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(suffix) }
            .map { it.name.removeSuffix(suffix) }

    // ------------------------------------------------------------------ 判据 ①②：改名重导复用同一身份

    @Test
    fun `同一作者包改源文件名重导——复用同一盘上身份且只留一份产物`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp)
        val rt2 = rt2Of(tmp)
        val declared = "eratw.c1demo"

        // 第一版：一个源。
        val first = imported(
            controller.import(
                listOf(PickedModFile("c1-v1.ZIP", authorZip(declared, "1.0", "C1_ONE.ERB" to erb("B_C1_ONE")))),
            ),
        )
        val id = first.patchFileName.removeSuffix(ModPackageInventory.MODULE_EXTENSION)
        assertEquals("首装身份 = 内容哈希（既有行为）", controller.packageIdFor(listOf("C1_ONE.ERB")), id)
        assertTrue("身份台账侧车应落盘", File(rt2, id + ModPackageInventory.PACK_ID_EXTENSION).isFile)
        assertEquals(
            "台账内容 = 作者自述包名",
            declared,
            ModPackageIdentity.readDeclaredId(rt2, id),
        )

        // 第二版：**源文件名全改了**（内容哈希必然不同）。按旧语义这会派生第二个包。
        val renamed = listOf("C1_RENAMED.ERB", "C1_EXTRA.ERB")
        assertNotEquals("前提：改名后的内容哈希确实变了", id, controller.packageIdFor(renamed))
        val second = imported(
            controller.import(
                listOf(
                    PickedModFile(
                        "c1-v2.ZIP",
                        authorZip(
                            declared,
                            "1.1",
                            renamed[0] to erb("B_C1_RENAMED"),
                            renamed[1] to erb("B_C1_EXTRA"),
                        ),
                    ),
                ),
            ),
        )

        // ① 不产生第二份身份：产物名仍是原身份。
        assertEquals("改名重导必须落回原身份", id + ModPackageInventory.MODULE_EXTENSION, second.patchFileName)
        assertEquals("盘上只该有一个容器", listOf(id), idsOnDisk(rt2, ModPackageInventory.MODULE_EXTENSION))
        assertEquals("盘上只该有一份台账", listOf(id), idsOnDisk(rt2, ModPackageInventory.PACK_ID_EXTENSION))
        assertEquals("盘上只该有一份 manifest", listOf(id), idsOnDisk(rt2, ModPackageInventory.MANIFEST_EXTENSION))

        // ② 同一 storage 段：`.sources` 原地替换成新源名单（不是新开一段）。
        val stored = File(rt2, id + ModPackageInventory.SOURCES_EXTENSION).readLines()
            .filter { it.isNotBlank() }
            .toSet()
        assertEquals("留档源名单换成新源", renamed.toSet(), stored)
        assertFalse("旧源名不该再留在 provenance 里", "C1_ONE.ERB" in stored)

        // ③ 三态读数不回退：旧 manifest 在场 ⇒ 版本变更而非「首次安装」。
        assertEquals(ImportVersionChange.Changed("1.0", "1.1"), second.versionChange)
    }

    // ------------------------------------------------------------------ 判据 ③：三态读数不回退

    @Test
    fun `同身份重导三态读数不回退——首次安装 到 重装 到 版本变更`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp)
        val declared = "eratw.c1states"
        val source = "C1_STATE.ERB" to erb("B_C1_STATE")

        val first = imported(
            controller.import(listOf(PickedModFile("state-1.ZIP", authorZip(declared, "1.0", source)))),
        )
        assertEquals("首装", ImportVersionChange.FirstInstall, first.versionChange)

        val same = imported(
            controller.import(listOf(PickedModFile("state-1-again.ZIP", authorZip(declared, "1.0", source)))),
        )
        assertEquals("同版本重装", ImportVersionChange.Reinstall("1.0"), same.versionChange)

        val bumped = imported(
            controller.import(listOf(PickedModFile("state-2.ZIP", authorZip(declared, "2.0", source)))),
        )
        assertEquals("版本变更", ImportVersionChange.Changed("1.0", "2.0"), bumped.versionChange)
        assertEquals("三次都落在同一个身份上", first.patchFileName, bumped.patchFileName)
    }

    // ------------------------------------------------------------------ 反向面一：跨包同名源整包拒导

    @Test
    fun `跨包同名源整包拒导且盘上零改动`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp)
        val rt2 = rt2Of(tmp)
        val sharedName = "C1_SHARED.ERB"

        val first = imported(
            controller.import(
                listOf(
                    PickedModFile(
                        "owner.ZIP",
                        authorZip("eratw.c1owner", "1.0", sharedName to erb("B_C1_OWNER")),
                    ),
                ),
            ),
        )
        val ownerId = first.patchFileName.removeSuffix(ModPackageInventory.MODULE_EXTENSION)
        val sourcesBefore = File(rt2, ownerId + ModPackageInventory.SOURCES_EXTENSION).readBytes()
        val manifestBefore = File(rt2, ownerId + ModPackageInventory.MANIFEST_EXTENSION).readBytes()

        val rejected = failedOf(
            controller.import(
                listOf(
                    PickedModFile(
                        "intruder.ZIP",
                        authorZip("eratw.c1intruder", "1.0", sharedName to erb("B_C1_INTRUDER")),
                    ),
                ),
            ),
        )
        assertEquals("同名源冲突按身份面拒导", ModImportFailureKind.IDENTITY, rejected.kind)
        assertTrue("文案点名冲突的源文件：${rejected.message}", rejected.message.contains(sharedName))
        assertTrue("文案点名占用者：${rejected.message}", rejected.message.contains("eratw.c1owner"))

        // 盘上零改动：占用者的源与 manifest 一个字节没变，也没有第二份身份。
        assertArrayEquals(sourcesBefore, File(rt2, ownerId + ModPackageInventory.SOURCES_EXTENSION).readBytes())
        assertArrayEquals(manifestBefore, File(rt2, ownerId + ModPackageInventory.MANIFEST_EXTENSION).readBytes())
        assertEquals("不得为被拒的包落任何产物", listOf(ownerId), idsOnDisk(rt2, ModPackageInventory.MODULE_EXTENSION))
        assertEquals("不得为被拒的包落身份台账", listOf(ownerId), idsOnDisk(rt2, ModPackageInventory.PACK_ID_EXTENSION))
    }

    // ------------------------------------------------------------------ 反向面二：无 pack.json 的老包逐字不变

    @Test
    fun `无作者自述包名的老包——身份仍走内容哈希且不写台账`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp)
        val rt2 = rt2Of(tmp)
        val zip = zipOf("KOJO_LEGACY.ERB" to erb("B_LEGACY").toByteArray(Charsets.UTF_8))

        val detail = imported(controller.import(listOf(PickedModFile("legacy.ZIP", zip))))
        val id = controller.packageIdFor(listOf("KOJO_LEGACY.ERB"))
        assertEquals("老包身份 = 内容哈希（C1 之前逐字相同）", id + ModPackageInventory.MODULE_EXTENSION, detail.patchFileName)
        assertNull("没有作者身份就没有台账行", ModPackageIdentity.readDeclaredId(rt2, id))
        assertFalse(
            "老包不该凭空多出一份 .packid",
            File(rt2, id + ModPackageInventory.PACK_ID_EXTENSION).exists(),
        )
    }

    // ------------------------------------------------------------------ 台账本体：坏档不猜、清档幂等

    @Test
    fun `台账坏档不猜——读 null 且重导退回内容身份`() {
        val tmp = tempDir()
        val rt2 = rt2Of(tmp).apply { mkdirs() }
        val stale = "kojo-dead0001"
        File(rt2, stale + ModPackageInventory.PACK_ID_EXTENSION).writeText("这不是台账")

        assertNull("坏档读 null（不猜作者身份）", ModPackageIdentity.readDeclaredId(rt2, stale))
        val resolution = ModPackageIdentity.resolve(
            rt2Dir = rt2,
            contentId = "kojo-feed0002",
            declaredId = "eratw.c1broken",
            sourceNames = listOf("C1_BROKEN.ERB"),
        )
        assertEquals(
            "坏档 ⇒ 没有可命中的台账，退回内容身份",
            ModPackageIdentity.Resolution.Resolved("kojo-feed0002", reused = false),
            resolution,
        )

        // 清档幂等：没台账也算清成功；写后再清必须真的删掉。
        assertTrue(ModPackageIdentity.clear(rt2, stale))
        ModPackageIdentity.record(rt2, stale, "eratw.c1again")
        assertEquals("eratw.c1again", ModPackageIdentity.readDeclaredId(rt2, stale))
        assertTrue(ModPackageIdentity.clear(rt2, stale))
        assertNull(ModPackageIdentity.readDeclaredId(rt2, stale))
    }

    private companion object {
        const val PACK_META_ENTRY = "eratw-pack.json"
        const val BASE_SHA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
