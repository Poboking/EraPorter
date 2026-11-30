package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ModuleDescriptor
import com.eratw.port.platform.storage.ModStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3C 纯 DEX 代码包导入合同的定向单测（modgen `pack-dex` 产物的导入端闭环）。
 *
 * 合同（[ModDexPackImport]）：外层 zip 根级恰一份 `code.mod` + 恰一份 `<pkg>.manifest`，
 * 三方 packageId（文件名前缀 / manifest descriptor / 内层 manifest.json）必须一致；落盘面 =
 * `mods/rt2/<pkg>.manifest` + 空名单 provenance + `mods/rt2/code/<pkg>/<sha16>.mod`，
 * **不写空 `.erbm`**；导入不写信任标记，装载期照旧由 [ModDexGate] / [ModTrustStore] 拦。
 *
 * 反向六证明：外层身份错配 / 内层身份错配 / manifest 字节损坏 / 多份 manifest 一律
 * fail-closed 且盘面零残留；重导同名包换字节后旧信任（SHA256 绑定）不再放行新版产物。
 */
class ModImportPureDexPackTest {

    /** 自述包身份（非 `kojo-` 前缀：走 manifest 自述身份落盘，与成品包同口径）。 */
    private val packageId = "eratw.dexpack.demo"

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private fun root(): File = Files.createTempDirectory("pure-dex-pack").toFile()

    private fun controllerAt(root: File): ModImportController = ModImportController(
        modStore = ModStore(File(root, "mods")),
        baseSource = { BaseCompileContext(emptyMetadata(), emptyBaseCounts(), BASE_SHA, csvDir = null) },
        gameRoot = root,
    )

    /** 纯 DEX 包不触编译链，base 上下文只需构造得出来（空侧车 + 全零计数）。 */
    private fun emptyMetadata(): BootMetadata = BootMetadata(functions = emptyList(), methodTypes = emptyMap())

    private fun emptyBaseCounts(): PatchCompiler.BaseCounts = PatchCompiler.BaseCounts(
        instructionCount = 0,
        functionCount = 0,
        statementCount = 0,
        stringCount = 0,
        longCount = 0,
        exprCount = 0,
    )

    private fun rt2Of(root: File): File = File(File(root, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)

    /** 内层 `code.mod`：非空 `classes.dex` + 内层清单 `manifest.json`（键 packageId）。 */
    private fun innerCodeMod(declaredPackageId: String, dexSeed: Int): ByteArray = zipOf(
        listOf(
            "classes.dex" to ByteArray(DEX_BYTES) { dexSeed.toByte() },
            "manifest.json" to innerManifestJson(declaredPackageId),
        ),
    )

    private fun innerManifestJson(pkg: String): ByteArray =
        """{"packageId":"$pkg","entryClass":"a.B","version":"1.0.0"}""".toByteArray(Charsets.UTF_8)

    private fun manifestFor(manifestPackageId: String, version: String = "1.0.0"): ByteArray =
        ManifestCodec.encode(ModuleDescriptor(packageId = manifestPackageId, version = version))

    /** 外层包：根级 `code.mod` + `<pkg>.manifest`（`extraManifests` 供「多份 manifest」反向用例）。 */
    private fun outerPack(
        declaredPackageId: String,
        inner: ByteArray,
        manifest: ByteArray,
        extraManifests: List<String> = emptyList(),
    ): ByteArray {
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries += "code.mod" to inner
        entries += "$declaredPackageId.manifest" to manifest
        for (name in extraManifests) entries += name to manifest
        return zipOf(entries)
    }

    private fun importPackOf(root: File, zip: ByteArray): ModImportOutcome =
        controllerAt(root).import(listOf(PickedModFile("pure-dex.zip", zip, fromArchive = true)))

    // ------------------------------------------------------------------
    // 正向：合法纯 DEX 包导入成功
    // ------------------------------------------------------------------

    @Test
    fun `合法纯 DEX 包导入成功且盘面只有载体与内容寻址产物`() {
        val root = root()
        val inner = innerCodeMod(packageId, 1)
        val outcome = importPackOf(root, outerPack(packageId, inner, manifestFor(packageId)))
        val detail = (outcome as ModImportOutcome.Imported).detail
        assertTrue("形态应标记为纯 DEX 代码包", detail.codePackOnly)
        assertTrue("纯 DEX 包没有留档源文件", detail.sourceFileNames.isEmpty())
        val rt2 = rt2Of(root)
        val manifest = File(rt2, packageId + ModPackageInventory.MANIFEST_EXTENSION)
        assertTrue("manifest 未落盘", manifest.isFile)
        val decoded = ManifestCodec.decode(manifest.readBytes())
        assertEquals("落盘 manifest 的包身份须与文件名同源", packageId, decoded.packageId)
        assertEquals("1.0.0", decoded.version)
        val sources = File(rt2, packageId + ModPackageInventory.SOURCES_EXTENSION)
        assertEquals("provenance 必须是空名单", "\n", sources.readText(Charsets.UTF_8))
        assertFalse(
            "纯 DEX 包不得写空 .erbm",
            File(rt2, packageId + ModPackageInventory.MODULE_EXTENSION).exists(),
        )
        assertSingleArtifact(rt2, inner)
        assertFalse("导入不得自动信任", ModTrustStore.isTrusted(rt2, packageId))
        assertTrue("暂存残留：${tmpDirsUnder(root)}", tmpDirsUnder(root).isEmpty())
    }

    /** 内容寻址面：`code/<pkg>/` 恰一件 `<sha16>.mod`，键 = 内层 code.mod 字节摘要前 16 位。 */
    private fun assertSingleArtifact(rt2: File, inner: ByteArray) {
        val artifacts = ModCodeStore(rt2).list(packageId)
        assertEquals("同一份 code.mod 只应有一件产物", 1, artifacts.size)
        assertEquals(sha256Hex(inner).substring(0, SHA_PREFIX_LENGTH), artifacts[0].sha256Hex)
        assertTrue("产物文件缺失", artifacts[0].file.isFile)
        assertEquals("产物字节必须与内层 code.mod 逐字节相同", inner.size.toLong(), artifacts[0].sizeBytes)
    }

    // ------------------------------------------------------------------
    // 反向 ①：三方 packageId 错配（外层文件名 ↔ descriptor）
    // ------------------------------------------------------------------

    @Test
    fun `外层 manifest 文件名与 descriptor 包身份错配时拒收且零残留`() {
        val root = root()
        val zip = outerPack(
            "eratw.dexpack.file",
            innerCodeMod("eratw.dexpack.file", 1),
            manifestFor("eratw.dexpack.other"),
        )
        val failed = importPackOf(root, zip) as ModImportOutcome.Failed
        assertEquals(ModImportFailureKind.IDENTITY, failed.kind)
        assertNoResidue(root, "eratw.dexpack.file")
        assertNoResidue(root, "eratw.dexpack.other")
    }

    // ------------------------------------------------------------------
    // 反向 ②：三方 packageId 错配（外层 ↔ 内层 manifest.json）
    // ------------------------------------------------------------------

    @Test
    fun `内层 manifest_json 包身份与外包不一致时拒收且零残留`() {
        val root = root()
        val inner = innerCodeMod("eratw.dexpack.other", 1)
        val zip = outerPack(packageId, inner, manifestFor(packageId))
        val failed = importPackOf(root, zip) as ModImportOutcome.Failed
        assertEquals(ModImportFailureKind.IDENTITY, failed.kind)
        assertNoResidue(root, packageId)
        assertNoResidue(root, "eratw.dexpack.other")
    }

    // ------------------------------------------------------------------
    // 反向 ③：manifest 字节损坏
    // ------------------------------------------------------------------

    @Test
    fun `manifest 字节损坏时拒收且零残留`() {
        val root = root()
        val zip = outerPack(packageId, innerCodeMod(packageId, 1), ByteArray(BAD_MANIFEST_BYTES) { 9 })
        val failed = importPackOf(root, zip) as ModImportOutcome.Failed
        assertEquals(ModImportFailureKind.IDENTITY, failed.kind)
        assertNoResidue(root, packageId)
    }

    // ------------------------------------------------------------------
    // 反向 ④：多份 manifest 条目
    // ------------------------------------------------------------------

    @Test
    fun `外层出现多份 manifest 条目时拒收且零残留`() {
        val root = root()
        val zip = outerPack(
            packageId,
            innerCodeMod(packageId, 1),
            manifestFor(packageId),
            extraManifests = listOf("eratw.dexpack.other.manifest"),
        )
        val failed = importPackOf(root, zip) as ModImportOutcome.Failed
        assertEquals(ModImportFailureKind.IDENTITY, failed.kind)
        assertNoResidue(root, packageId)
        assertNoResidue(root, "eratw.dexpack.other")
    }

    // ------------------------------------------------------------------
    // 预览一致性：预览面认得出纯 DEX 包（否则玩家选包时看不到代码面）
    // ------------------------------------------------------------------

    @Test
    fun `预览面认出纯 DEX 包的代码面身份`() {
        val root = root()
        val zip = outerPack(packageId, innerCodeMod(packageId, 1), manifestFor(packageId))
        val picked = listOf(PickedModFile("pure-dex.zip", zip, fromArchive = true))
        val ready = ModImportPreview.compute(picked, rt2Of(root)) as Preview.Ready
        assertEquals("预览代码面须带上代码包身份", packageId, ready.code.codePackPackageId)
    }

    // ------------------------------------------------------------------
    // 重导覆盖：同名新字节 ⇒ 新产物 + 旧信任不再放行新版
    // ------------------------------------------------------------------

    @Test
    fun `重导同名包换字节后旧信任不放行新产物`() {
        val root = root()
        val innerV1 = innerCodeMod(packageId, 1)
        assertTrue(
            importPackOf(root, outerPack(packageId, innerV1, manifestFor(packageId, "1.0.0")))
                is ModImportOutcome.Imported,
        )
        val rt2 = rt2Of(root)
        assertTrue("首版信任标记应写成功", ModTrustStore.trust(rt2, packageId))
        assertTrue(ModDexGate.isTrustedForArtifact(rt2, packageId, sha256Hex(innerV1)))
        val innerV2 = innerCodeMod(packageId, 2)
        assertTrue(
            importPackOf(root, outerPack(packageId, innerV2, manifestFor(packageId, "2.0.0")))
                is ModImportOutcome.Imported,
        )
        assertEquals("2.0.0", ManifestCodec.decode(File(rt2, packageId + ".manifest").readBytes()).version)
        assertSingleArtifact(rt2, innerV2)
        assertFalse(
            "换字节重导后旧标记不得放行新版产物",
            ModDexGate.isTrustedForArtifact(rt2, packageId, sha256Hex(innerV2)),
        )
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 失败路径的零残留判据：三件套、code/<pkg>/ 与任何暂存目录都不许留在盘上。 */
    private fun assertNoResidue(root: File, checkedPackageId: String) {
        val rt2 = rt2Of(root)
        val leftovers = listOf(
            ModPackageInventory.MANIFEST_EXTENSION,
            ModPackageInventory.SOURCES_EXTENSION,
            ModPackageInventory.MODULE_EXTENSION,
        ).map { checkedPackageId + it }.filter { File(rt2, it).exists() }
        assertTrue("失败路径残留正式件：$leftovers", leftovers.isEmpty())
        assertFalse("失败路径残留代码产物目录", File(File(rt2, MOD_CODE_DIR_NAME), checkedPackageId).exists())
        assertTrue("失败路径残留暂存目录：${tmpDirsUnder(root)}", tmpDirsUnder(root).isEmpty())
    }

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val sink = ByteArrayOutputStream()
        ZipOutputStream(sink).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return sink.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val text = StringBuilder(digest.size * HEX_DIGITS_PER_BYTE)
        for (b in digest) {
            val value = b.toInt() and BYTE_MASK
            text.append(HEX_DIGITS[value ushr NIBBLE_BITS]).append(HEX_DIGITS[value and NIBBLE_MASK])
        }
        return text.toString()
    }

    /** `root` 树下所有暂存目录名（`.tmp-` 子串即暂存面，与导入链同源）。 */
    private fun tmpDirsUnder(root: File): List<String> =
        root.walkTopDown().filter { it.isDirectory && ModImportAssets.TEMP_SUFFIX in it.name }
            .map { it.name }
            .toList()

    private companion object {
        private val BASE_SHA = "a".repeat(64)
        private const val DEX_BYTES = 32
        private const val BAD_MANIFEST_BYTES = 8
        private const val SHA_PREFIX_LENGTH = 16
        private const val HEX_DIGITS_PER_BYTE = 2
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F
        private const val BYTE_MASK = 0xFF
        private const val HEX_DIGITS = "0123456789abcdef"
    }
}
