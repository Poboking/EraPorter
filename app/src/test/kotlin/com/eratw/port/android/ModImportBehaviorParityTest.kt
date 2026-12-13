package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ModuleDescriptor
import com.eratw.port.core.proc.FuncMeta
import com.eratw.port.platform.storage.ModStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * E3-2 **行为对照装置**（阿尼第 2 步前置判据：装置先立、代码后动）。
 *
 * 一条用例跑完固定夹具集，把每个场景的**可观测行为**压成一份文本快照，与仓库里的基准
 * `src/test/resources/import-behavior-golden.txt` 逐行比对。快照包含四类事实：
 *
 * 1. **盘面**：`mods/` 下每个文件的相对路径 + SHA-256（逐字节，不是「没报错」）；
 * 2. **失败面**：`ModImportOutcome.Failed` 的 kind 与玩家可见文案原文；
 * 3. **成功页读数**：[ImportedPatchDetail] 的每个字段（含告警清单**顺序**）；
 * 4. **相位序**：`ModImportProgress` 的 (stage, overall, done/total) 序列——相位切分最容易
 *    「位置搬了、顺序变了」，进度序列是链内发的，不是测试猜的。
 *
 * 另外每场景都扫 `mods/` 下的 `.tmp` / `.bak` / `.journal` / `.staging` 残留，非空即快照里
 * 出现 `residue:` 行（A1/A2 的半套产物判据）。
 *
 * ## 基准怎么来的（不是手写，是重构前真跑出来的）
 *
 * 文件不存在时本用例**写基准并失败一次**（`golden.created`），第二次起才比对。E3-2 的基准
 * 由 `f9b71172b`（重构前）跑三次生成——所以「前后逐字节相同」是两次真实运行的对照，不是
 * 我对 diff 的目测。基准有意钉住**产物字节**：将来谁改了编译器/编码器导致 `.erbm` 变字节，
 * 本用例会红，那时按当时的版本重新采集基准，并在提交信息里说明——**不许**删断言换绿。
 *
 * ## 覆盖边界（照实说）
 *
 * 覆盖 = 口上源链（zip / 直选 / 混装 / 去重 / chara 模板 / 前置缺 / 非法名）+ 空包路由
 * （纯资源载体 / 纯 DEX 包 / 带 code.mod 无源）+ 加密 zip 三态（无密码 / 错密码 / 对密码）
 * + 四件套提交失败（A1 回滚面）+ 取消三点（UNPACK 前 / COMPILE 后 / 写盘段后封印）。
 * **不覆盖**：成品包（`ModFinC3PackagedImport`，夹具要先真编译一份模块，归它自己的
 * `ModFinC3PackagedImportTest`）、代码产物面（`ModImportCodeArtifactsTest` /
 * `ModImportControllerTest` 的 A1 负控）——这些路由搬动时随各自定向用例一起复验。
 */
class ModImportBehaviorParityTest {

    // ------------------------------------------------------------------
    // 夹具（与 ModImportControllerTest 同源口径，测试类之间不共享 private，复制一份）
    // ------------------------------------------------------------------

    private fun tempDir(): File = Files.createTempDirectory("eratw-parity").toFile()

    private fun miniMetadata(): BootMetadata {
        val names = listOf("A_ONE", "A_TWO", "A_SUM", "A_DEF")
        val argCounts = mapOf("A_TWO" to 1, "A_DEF" to 3)
        return BootMetadata(
            functions = names.mapIndexed { i, name ->
                FuncMeta(
                    index = i,
                    key = name,
                    name = name,
                    isMethod = name == "A_SUM",
                    argIntCount = argCounts[name] ?: 0,
                    argStrCount = 0,
                    returnsStr = false,
                    defIndex = i,
                    position = "mini.ERB:${i + 1}",
                )
            },
            methodTypes = mapOf("A_SUM" to BootMetadata.MethodType.INT),
        )
    }

    private fun contextOf(): BaseCompileContext = BaseCompileContext(
        miniMetadata(),
        PatchCompiler.BaseCounts(4000, 4, 100, 10, 5, 20),
        "parity-base-sha",
        csvDir = null,
    )

    private fun controllerIn(
        tmp: File,
        cancellation: ModImportCancellation? = null,
        onProgress: ((ModImportProgress) -> Unit)? = null,
    ): ModImportController = ModImportController(
        modStore = ModStore(File(tmp, "mods")),
        baseSource = { contextOf() },
        gameRoot = tmp,
        onProgress = onProgress,
        cancellation = cancellation,
    )

    private val patchSource = """
        @B_HELLO
        CALL A_ONE(3)
        PRINTL HELLO_PATCH
        RETURN 0
    """.trimIndent() + "\n"

    /** 同落盘名、不同函数体：重导同包换字节（A1 回滚面要能分辨新旧产物）。 */
    private val patchSourceV2 = """
        @B_HELLO_2
        CALL A_ONE(4)
        PRINTL HELLO_PATCH_V2
        RETURN 0
    """.trimIndent() + "\n"

    /** 函数内 GLOBAL #DIM：编译期确定性拒绝（与 ModImportControllerTest 的 I6 用例同源）。 */
    private val badCompileSource = "@B_GLOBAL\n#DIM GLOBAL G_SIDE, 1\nRETURN 0\n"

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

    /**
     * 时间戳固定的 zip：**会被逐字节落盘**的条目必须用它（纯 DEX 包的 `code.mod` 内层 zip
     * 原样进 `mods/rt2/code/<pkg>/<sha16>.mod`，地址键 = 内容摘要；`ZipEntry` 缺省时间取当前钟，
     * 跨两次运行就不同——那是装置自身的非确定性，不是产品行为）。
     *
     * 时间还必须与**运行机时区**无关：`ZipOutputStream` 把 `ZipEntry` 的 epoch 按 JVM 默认时区
     * 换算成 DOS date/time 字段，同一 epoch 在 UTC+8 写成 08:00、在 UTC 写成 00:00，内层 zip 的
     * 地址键（内容摘要）随之不同 —— 2026-11-30 公开仓 CI 首差即此（S12 纯 DEX 包的 `.mod` 名与
     * sha 各差一处）。这里取一个在任何时区都落在 DOS 可表示区间的 epoch（避免额外的时间戳扩展
     * 字段），再把两条记录的 DOS 时间字段统一改写成 1980-01-01 00:00。
     */
    private fun zipOfFixedTime(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name).apply { time = FIXED_ZIP_EPOCH_MILLIS })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return normalizeZipTimestamps(out.toByteArray())
    }

    /**
     * 把 zip 里每个条目（本地文件头 + 中央目录记录）的 DOS 时间字段钉成 1980-01-01 00:00。
     * 只动时间字段，不改长度、偏移与其余字节；EOCD → 中央目录 → 本地头的偏移链照签名校验。
     */
    private fun normalizeZipTimestamps(zip: ByteArray): ByteArray {
        val out = zip.copyOf()
        var eocd = out.size - EOCD_SIZE
        while (eocd >= 0 && !(out[eocd] == 0x50.toByte() && out[eocd + 1] == 0x4b.toByte() &&
                out[eocd + 2] == 0x05.toByte() && out[eocd + 3] == 0x06.toByte())
        ) {
            eocd--
        }
        require(eocd >= 0) { "zip 缺 EOCD 记录" }
        var central = readU32(out, eocd + 16)
        repeat(readU16(out, eocd + 10)) {
            require(readU32(out, central) == CENTRAL_SIGNATURE) { "中央目录记录签名不符" }
            writeU16(out, central + 12, 0)
            writeU16(out, central + 14, DOS_DATE_1980)
            val local = readU32(out, central + 42)
            require(readU32(out, local) == LOCAL_SIGNATURE) { "本地文件头签名不符" }
            writeU16(out, local + 10, 0)
            writeU16(out, local + 12, DOS_DATE_1980)
            central += CENTRAL_HEADER_SIZE + readU16(out, central + 28) +
                readU16(out, central + 30) + readU16(out, central + 32)
        }
        return out
    }

    private fun readU16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun readU32(b: ByteArray, at: Int): Int = readU16(b, at) or (readU16(b, at + 2) shl 16)

    private fun writeU16(b: ByteArray, at: Int, value: Int) {
        b[at] = value.toByte()
        b[at + 1] = (value ushr 8).toByte()
    }

    private fun packMetaJson(packageId: String, requires: String = ""): ByteArray {
        val requiresField = if (requires.isEmpty()) "" else ",\"requires\":[$requires]"
        return ("{\"schema\":1,\"packageId\":\"$packageId\",\"version\":\"1\"" + requiresField + "}")
            .toByteArray(Charsets.UTF_8)
    }

    private fun encryptedFixture(): ByteArray {
        val stream = javaClass.getResourceAsStream("/zipcrypto/aes256.zip")
            ?: throw AssertionError("缺夹具 aes256.zip")
        return stream.use { it.readBytes() }
    }

    // ------------------------------------------------------------------
    // 快照采集
    // ------------------------------------------------------------------

    /** 与 [ModImportProgress] 一一对应的一发读数；overall 用定点四位，跨平台不受浮点打印差异影响。 */
    private fun progressLine(progress: ModImportProgress): String =
        "${progress.stage}|${String.format(Locale.ROOT, "%.4f", progress.overall)}|" +
            "${progress.done}/${progress.total}"

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** `mods/` 下全部文件的相对路径 → SHA-256（排序保证行序稳定）。 */
    private fun digestsOf(root: File, onlyRt2FourPiece: Boolean = false): Map<String, String> {
        val mods = File(root, "mods")
        val out = sortedMapOf<String, String>()
        if (!mods.isDirectory) return out
        val fourSuffixes = listOf(
            ModPackageInventory.SOURCES_EXTENSION,
            ModPackageInventory.FINGERPRINT_EXTENSION,
            ModPackageInventory.MANIFEST_EXTENSION,
            ModPackageInventory.MODULE_EXTENSION,
        )
        mods.walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = file.relativeTo(mods).path.replace('\\', '/')
            if (onlyRt2FourPiece && fourSuffixes.none { rel.endsWith(it) }) return@forEach
            out[rel] = sha256(file)
        }
        return out
    }

    /** 残留面：暂存 / 备份 / journal（A1/A2 半套产物的判据，正常情况下恒空）。 */
    private fun residuesOf(root: File): List<String> {
        val mods = File(root, "mods")
        if (!mods.isDirectory) return emptyList()
        val markers = listOf(".tmp", ".bak", ".journal", ".staging")
        return mods.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(mods).path.replace('\\', '/') }
            .filter { rel -> markers.any { rel.endsWith(it) } }
            .sorted()
            .toList()
    }

    private fun outcomeText(outcome: ModImportOutcome): List<String> = when (outcome) {
        is ModImportOutcome.Imported -> {
            val d = outcome.detail
            listOf(
                "outcome: Imported",
                "detail.patchFileName: ${d.patchFileName}",
                "detail.functionCount: ${d.functionCount}",
                "detail.overrideCount: ${d.overrideCount}",
                "detail.instructionCount: ${d.instructionCount}",
                "detail.entryFunction: ${d.entryFunction}",
                "detail.sourceFileNames: ${d.sourceFileNames}",
                "detail.parseWarnings: ${d.parseWarnings}",
                "detail.modRuntimeOffHint: ${d.modRuntimeOffHint}",
                "detail.resourceEntryCount: ${d.resourceEntryCount}",
                "detail.resourceWarnings: ${d.resourceWarnings}",
                "detail.versionChange: ${d.versionChange}",
                "detail.packMetaWarnings: ${d.packMetaWarnings}",
                "detail.engineApiWarning: ${d.engineApiWarning}",
                "detail.assetPackOnly: ${d.assetPackOnly}",
                "detail.charaTemplateEntryCount: ${d.charaTemplateEntryCount}",
                "detail.codeGateHint: ${d.codeGateHint}",
                "detail.engineTooOld: ${d.engineTooOld}",
                "detail.packagedModuleOnly: ${d.packagedModuleOnly}",
                "detail.codePackOnly: ${d.codePackOnly}",
            )
        }
        is ModImportOutcome.Failed -> listOf(
            "outcome: Failed(${outcome.kind})",
            "failure.message: ${outcome.message}",
        )
        is ModImportOutcome.Cancelled -> listOf("outcome: Cancelled")
    }

    /** 一次导入调用的采集结果：结果行 + 进度序列。 */
    private data class Step(
        val label: String,
        val lines: List<String>,
        val progress: List<String>,
    )

    /**
     * 导入调用的可选注入面（形参束：`runImport` 的直接参数保持 4 个以内，过 detekt
     * `LongParameterList` 的增量闸；不是为凑数，注入点本来就只有这两类）。
     */
    private class ImportHooks(
        val fourPieceMove: ((File, File) -> Unit)? = null,
        val progress: List<String> = emptyList(),
    )

    private fun runImport(
        label: String,
        controller: ModImportController,
        files: List<PickedModFile>,
        password: String? = null,
        hooks: ImportHooks = ImportHooks(),
    ): Step {
        val outcome = try {
            controller.import(
                files,
                password = password,
                fourPieceMove = hooks.fourPieceMove,
            )
        } catch (cancelled: ModImportCancelledException) {
            // 取消是控制流（生产折点 = modImportEventFor）。异常本身要留用：确认带文案，
            // 而不是把任意异常当取消咽掉（SwallowedException 的实质要求）。
            check(cancelled.message != null) { "取消异常必须带玩家可见文案" }
            ModImportOutcome.Cancelled
        }
        return Step(label, outcomeText(outcome), hooks.progress)
    }

    /**
     * 跑一个场景：每次导入的 (结果 + 进度) 与最终盘面 / 残留拼成快照。
     *
     * [root] 由场景自建（需要「先装一版再失败」的场景共用同一个根）。
     */
    private fun snapshot(
        name: String,
        root: File,
        steps: List<Step>,
        extra: List<String> = emptyList(),
        onlyRt2FourPiece: Boolean = false,
    ): String = buildString {
        appendLine("## case: $name")
        for (step in steps) {
            appendLine("import[${step.label}]:")
            for (line in step.lines) appendLine("  $line")
            appendLine("  progress: ${step.progress.joinToString(" ; ")}")
        }
        for (line in extra) appendLine(line)
        val digests = digestsOf(root, onlyRt2FourPiece)
        appendLine("disk: ${digests.size} files")
        for ((path, digest) in digests) appendLine("  $path $digest")
        val residues = residuesOf(root)
        appendLine("residue: ${if (residues.isEmpty()) "none" else residues}")
    }

    /**
     * 采集一个「一次导入」的场景：新建根 + 控制器 + 进度收集器。
     *
     * 进度收集器必须在 [runImport] 前装到控制器上（构造器注入），所以这里把收集器交给
     * 场景再去建控制器——顺序固定，避免「先跑后收」的空读数。
     */
    private fun singleImportCase(
        name: String,
        password: String? = null,
        cancellation: ModImportCancellation? = null,
        cancelsAt: ModImportStage? = null,
        files: () -> List<PickedModFile>,
    ): String {
        val root = tempDir()
        val events = ArrayList<String>()
        val token = cancellation ?: if (cancelsAt != null) ModImportCancellation() else null
        val controller = controllerIn(
            root,
            cancellation = token,
            onProgress = { progress ->
                events += progressLine(progress)
                if (cancelsAt != null && progress.stage == cancelsAt) token?.request()
            },
        )
        val step = runImport("1", controller, files(), password, hooks = ImportHooks(progress = events.toList()))
        return snapshot(name, root, listOf(step))
    }

    // ------------------------------------------------------------------
    // 主判据
    // ------------------------------------------------------------------

    @Test
    fun `行为对照——重构前后产物逐字节与失败面逐字相同`() {
        val actual = buildScenarios()
        val goldenFile = goldenFile()
        if (!goldenFile.isFile) {
            goldenFile.parentFile?.mkdirs()
            goldenFile.writeText(actual, Charsets.UTF_8)
            throw AssertionError(
                "基准已生成：${goldenFile.absolutePath}（${actual.lines().size} 行）。" +
                    "这是装置的**第一次采集**，再跑一次即进入比对；基准必须由重构前的代码采集。",
            )
        }
        val expected = goldenFile.readText(Charsets.UTF_8)
        val expectedLines = expected.split('\n')
        val actualLines = actual.split('\n')
        val max = maxOf(expectedLines.size, actualLines.size)
        for (i in 0 until max) {
            val e = expectedLines.getOrNull(i)
            val a = actualLines.getOrNull(i)
            assertEquals(
                "行为对照第 ${i + 1} 行不同（基准 vs 当前）。基准 = ${goldenFile.name}，" +
                    "由重构前 $BASE_REF 采集；这一行不同即说明本次改动改变了可观测行为",
                e,
                a,
            )
        }
    }

    /** 全部场景拼成一份快照文本（行序固定，不做并行/随机）。 */
    private fun buildScenarios(): String = buildString {
        appendLine("# E3-2 导入链行为对照基准（重构前采集：$BASE_REF）")
        appendLine("# 生成方式：ModImportBehaviorParityTest 在基准缺失时写盘；改动代码后逐行比对。")
        append(scenarioZipTwoSources())
        append(scenarioDirectSource())
        append(scenarioReimportSameSet())
        append(scenarioCompileFailure())
        append(scenarioEmptyZip())
        append(scenarioRarOnly())
        append(scenarioMixedZipAndRar())
        append(scenarioPureAssetCarrier())
        append(scenarioDedupSameDiskName())
        append(scenarioCharaTemplates())
        append(scenarioCodeModWithoutSource())
        append(scenarioPureDexPack())
        append(scenarioDependencyMissing())
        append(scenarioInvalidDirectName())
        append(scenarioEncryptedNoPassword())
        append(scenarioEncryptedWrongPassword())
        append(scenarioEncryptedCorrectPassword())
        append(scenarioFourPieceFailureRollback())
        append(scenarioCancelBeforeUnpack())
        append(scenarioCancelAfterCompile())
        append(scenarioCancelAfterSealIgnored())
    }

    // ------------------------------------------------------------------
    // 场景（顺序 = 快照行序，别重排：重排会让基准整份错位）
    // ------------------------------------------------------------------

    private fun scenarioZipTwoSources(): String = singleImportCase("S01-zip-two-sources") {
        listOf(
            PickedModFile(
                "two.zip",
                zipOf(
                    "A_HELLO.ERB" to patchSource.toByteArray(Charsets.UTF_8),
                    "B_EXTRA.ERB" to "@B_EXTRA\nPRINTL EXTRA\nRETURN 0\n".toByteArray(Charsets.UTF_8),
                ),
            ),
        )
    }

    private fun scenarioDirectSource(): String = singleImportCase("S02-direct-source") {
        listOf(PickedModFile("KOJO_DIRECT.ERB", patchSource.toByteArray(Charsets.UTF_8)))
    }

    private fun scenarioReimportSameSet(): String {
        val root = tempDir()
        val firstEvents = ArrayList<String>()
        val controller = controllerIn(root, onProgress = { firstEvents += progressLine(it) })
        val first = runImport(
            "1",
            controller,
            listOf(PickedModFile("KOJO_REIMPORT.ERB", patchSource.toByteArray(Charsets.UTF_8))),
            hooks = ImportHooks(progress = firstEvents.toList()),
        )
        val secondEvents = ArrayList<String>()
        val secondController = controllerIn(root, onProgress = { secondEvents += progressLine(it) })
        val second = runImport(
            "2",
            secondController,
            listOf(PickedModFile("KOJO_REIMPORT.ERB", patchSource.toByteArray(Charsets.UTF_8))),
            hooks = ImportHooks(progress = secondEvents.toList()),
        )
        return snapshot("S03-reimport-same-set", root, listOf(first, second))
    }

    private fun scenarioCompileFailure(): String = singleImportCase("S04-compile-failure") {
        listOf(PickedModFile("KOJO_BAD.ERB", badCompileSource.toByteArray(Charsets.UTF_8)))
    }

    private fun scenarioEmptyZip(): String = singleImportCase("S05-empty-zip") {
        listOf(
            PickedModFile(
                "empty_pack.zip",
                zipOf(
                    "readme.txt" to "x".toByteArray(Charsets.UTF_8),
                    "data.csv" to "y".toByteArray(Charsets.UTF_8),
                ),
            ),
        )
    }

    private fun scenarioRarOnly(): String = singleImportCase("S06-rar-only") {
        listOf(PickedModFile("kojo_v2.rar", "Rar!\u001a\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1)))
    }

    private fun scenarioMixedZipAndRar(): String = singleImportCase("S07-mixed-zip-and-rar") {
        listOf(
            PickedModFile("good.zip", zipOf("MIXED.ERB" to patchSource.toByteArray(Charsets.UTF_8))),
            PickedModFile("junk.rar", "Rar!\u001a\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1)),
        )
    }

    private fun scenarioPureAssetCarrier(): String = singleImportCase("S08-pure-asset-carrier") {
        listOf(
            PickedModFile(
                "assets.zip",
                zipOf(
                    PACK_META_ENTRY_NAME to packMetaJson("author.assets"),
                    "author.assets/readme.txt" to "hello-asset".toByteArray(Charsets.UTF_8),
                ),
            ),
        )
    }

    private fun scenarioDedupSameDiskName(): String = singleImportCase("S09-dedup-same-disk-name") {
        listOf(
            PickedModFile(
                "dup.zip",
                zipOf(
                    "sub/A_DUP.ERB" to patchSource.toByteArray(Charsets.UTF_8),
                    "other/A_DUP.ERB" to patchSourceV2.toByteArray(Charsets.UTF_8),
                ),
            ),
        )
    }

    private fun scenarioCharaTemplates(): String = singleImportCase("S10-chara-templates") {
        listOf(
            PickedModFile(
                "chara.zip",
                zipOf(
                    "CHARA_PATCH.ERB" to patchSource.toByteArray(Charsets.UTF_8),
                    "CSV/Chara/Chara999.csv" to "番号,999,\n".toByteArray(Charsets.UTF_8),
                ),
            ),
        )
    }

    private fun scenarioCodeModWithoutSource(): String = singleImportCase("S11-code-mod-without-source") {
        listOf(
            PickedModFile(
                "codeonly.zip",
                zipOf(CODE_MOD_ENTRY to "not-a-real-code-mod".toByteArray(Charsets.UTF_8)),
            ),
        )
    }

    private fun scenarioPureDexPack(): String {
        val packageId = "eratw.dexpack.parity"
        val inner = zipOfFixedTime(
            "classes.dex" to ByteArray(64) { 7 },
            "manifest.json" to
                """{"packageId":"$packageId","entryClass":"a.B","version":"1.0.0"}"""
                    .toByteArray(Charsets.UTF_8),
        )
        val manifest = ManifestCodec.encode(ModuleDescriptor(packageId = packageId, version = "1.0.0"))
        return singleImportCase("S12-pure-dex-pack") {
            listOf(
                PickedModFile(
                    "pure-dex.zip",
                    zipOf(
                        CODE_MOD_ENTRY to inner,
                        "$packageId.manifest" to manifest,
                    ),
                    fromArchive = true,
                ),
            )
        }
    }

    private fun scenarioDependencyMissing(): String = singleImportCase("S13-dependency-missing") {
        listOf(
            PickedModFile(
                "dep.zip",
                zipOf(
                    "A_PATCH.ERB" to patchSource.toByteArray(Charsets.UTF_8),
                    PACK_META_ENTRY_NAME to packMetaJson("author.depmod", requires = "\"eratw.nope\""),
                ),
            ),
        )
    }

    private fun scenarioInvalidDirectName(): String = singleImportCase("S14-invalid-direct-name") {
        listOf(PickedModFile("bad/name.ERB", patchSource.toByteArray(Charsets.UTF_8)))
    }

    private fun scenarioEncryptedNoPassword(): String = singleImportCase("S15-encrypted-no-password") {
        listOf(PickedModFile("kojo-locked.zip", encryptedFixture()))
    }

    private fun scenarioEncryptedWrongPassword(): String = singleImportCase(
        "S16-encrypted-wrong-password",
        files = { listOf(PickedModFile("kojo-locked.zip", encryptedFixture())) },
        password = "definitely-wrong",
    )

    private fun scenarioEncryptedCorrectPassword(): String = singleImportCase(
        "S17-encrypted-correct-password",
        files = { listOf(PickedModFile("kojo-locked.zip", encryptedFixture())) },
        password = "gege1234",
    )

    /**
     * A1 边界：先装 v1（同落盘名、v1 函数体），再导 v2 并注入「第一次换名就抛」——
     * 四件套必须逐字节仍是 v1。**只比对 rt2 四件套**：① 后置的源留档在编译成功后已覆盖
     * （A4 既定语义：失败保留新源作下一轮重编的真相源），不属四件套回滚面。
     */
    private fun scenarioFourPieceFailureRollback(): String {
        val root = tempDir()
        val diskName = "KOJO_ROLLBACK.ERB"
        val firstEvents = ArrayList<String>()
        val firstController = controllerIn(root, onProgress = { firstEvents += progressLine(it) })
        val first = runImport(
            "1",
            firstController,
            listOf(PickedModFile(diskName, patchSource.toByteArray())),
            hooks = ImportHooks(progress = firstEvents.toList()),
        )
        val before = digestsOf(root, onlyRt2FourPiece = true)
        val secondEvents = ArrayList<String>()
        val secondController = controllerIn(root, onProgress = { secondEvents += progressLine(it) })
        var moveCalls = 0
        val failingMove: (File, File) -> Unit = { _, _ ->
            moveCalls++
            throw IOException("注入：四件套提交第 $moveCalls 次换名失败")
        }
        val second = runImport(
            "2",
            secondController,
            listOf(PickedModFile(diskName, patchSourceV2.toByteArray())),
            hooks = ImportHooks(failingMove, secondEvents.toList()),
        )
        val after = digestsOf(root, onlyRt2FourPiece = true)
        val extra = listOf(
            "a1.moveCalls: ${if (moveCalls > 0) ">0" else "0"}",
            "a1.rt2FourPieceBefore: $before",
            "a1.rt2FourPieceAfter: $after",
            "a1.rt2FourPieceUnchanged: ${before == after}",
        )
        return snapshot("S18-four-piece-failure-rollback", root, listOf(first, second), extra, onlyRt2FourPiece = true)
    }

    /** 取消①：解包相位就请求（盘上还没动）⇒ 抛取消，盘上零产物。 */
    private fun scenarioCancelBeforeUnpack(): String = singleImportCase(
        "S19-cancel-at-unpack",
        files = { listOf(PickedModFile("KOJO_CANCEL.ERB", patchSource.toByteArray(Charsets.UTF_8))) },
        cancelsAt = ModImportStage.UNPACK,
    )

    /** 取消②：编译相位请求 ⇒ 下一个边界（保存源之前）抛出，盘上零产物。 */
    private fun scenarioCancelAfterCompile(): String = singleImportCase(
        "S20-cancel-at-compile",
        files = { listOf(PickedModFile("KOJO_CANCEL2.ERB", patchSource.toByteArray(Charsets.UTF_8))) },
        cancelsAt = ModImportStage.COMPILE,
    )

    /** 取消③：写盘段才请求 ⇒ 封印已落下，取消必须无效、导入照常成功（封印点顺序的运行时证据）。 */
    private fun scenarioCancelAfterSealIgnored(): String = singleImportCase(
        "S21-cancel-after-seal-ignored",
        files = { listOf(PickedModFile("KOJO_CANCEL3.ERB", patchSource.toByteArray(Charsets.UTF_8))) },
        cancelsAt = ModImportStage.WRITE,
    )

    // ------------------------------------------------------------------
    // 基准文件位置
    // ------------------------------------------------------------------

    private fun goldenFile(): File {
        val candidates = listOf(
            File("src/test/resources/$GOLDEN_NAME"),
            File("../app/src/test/resources/$GOLDEN_NAME"),
        )
        return candidates.firstOrNull { it.parentFile?.isDirectory == true } ?: candidates.first()
    }

    private companion object {
        /**
         * 基准由重构前的主线提交采集（写进文件头，便于追溯）。
         *
         * 2026-12-13 重采：引擎 pin 5300cf3 → 1543e29 后 `.assetmap` 写侧 magic 升 v2
         * （`ERATW-ASSETMAP/1` → `/2`，新增 `FILE` 路径级覆盖类），盘面 digest 随之变；
         * 重采前后 437 行逐行对比只有 9 条 assetmap digest 不同，其余事实一字不差。
         */
        const val BASE_REF: String = "f9b71172b（首采）/ 1543e29f（2026-12-13 引擎 pin 重采）"

        const val GOLDEN_NAME: String = "import-behavior-golden.txt"

        const val PACK_META_ENTRY_NAME: String = "eratw-pack.json"

        const val CODE_MOD_ENTRY: String = "code.mod"

        /** 固定 zip 条目的 epoch（1985-11-05T00:53:20Z；任何时区的本地年都落在 DOS 可表示区间）。 */
        const val FIXED_ZIP_EPOCH_MILLIS: Long = 500_000_000_000L

        /** DOS date 字段：1980-01-01（DOS 时间下限，时间字段全 0 = 00:00:00）。 */
        const val DOS_DATE_1980: Int = 0x0021

        const val EOCD_SIZE: Int = 22
        const val CENTRAL_SIGNATURE: Int = 0x02014b50
        const val LOCAL_SIGNATURE: Int = 0x04034b50
        const val CENTRAL_HEADER_SIZE: Int = 46
    }
}
