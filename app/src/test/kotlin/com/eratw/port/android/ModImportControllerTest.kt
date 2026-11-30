package com.eratw.port.android


import com.eratw.port.core.compile.ErbProgramCompiler
import com.eratw.port.core.compile.ExprCallTable
import com.eratw.port.core.compile.FuncSig
import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.expr.OperandType
import com.eratw.port.core.lexer.LogicalLineReader
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.loader.ModPatchLoader
import com.eratw.port.core.mod.ErbModuleContainer
import com.eratw.port.core.mod.ModChainAssembler
import com.eratw.port.core.mod.ModChainRuntimePlan
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ManifestSource
import com.eratw.port.core.proc.FuncMeta
import com.eratw.port.core.stmt.FuncLabelStmt
import com.eratw.port.core.stmt.LineParser
import com.eratw.port.core.stmt.SharpStmt
import com.eratw.port.core.stmt.Statement
import com.eratw.port.core.stmt.SymbolTable
import com.eratw.port.platform.storage.ModStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R7-C5 导入链的出口判据（CONTRACT-R7-C §2/C5 ①–④，CONTRACT-R7.md §1.6 的 C5 承诺面）：
 *
 * 1. **编译成功落盘 `.patch`**：mini 侧车 + 合成 base 计数注入 [BaseCompileContextSource]，
 *    真 [PatchCompiler] / [ModStore] / [PatchArtifacts] 走全链；产物名与
 *    [ModPatchLoader.PATCH_EXTENSION] 对齐，源 `.ERB` 留档，产物读回（I8）与装载器
 *    [ModPatchLoader] 兼容（C5↔C4 的口径对齐钉子）。
 * 2. **I6 失败文案含文件:行**：全局 `#DIM` 补丁被编译期拒绝（I6-②），错误消息带
 *    源文件名与人读行号（I7 可定位）。
 * 3. **存储失败**：非法文件名 / 空字节被 [ModStore] 拒收，折成 STORAGE 态。
 * 4. **排序与扩展名口径**：多文件 sources 按文件名序（[ModStore.compareNames] 同源）、
 *    产物名规则、`.patch` 扩展名判定与 [ModPatchLoader] 的扫描口径同解。
 *
 * 全部纯 JVM：base 上下文注入（[BaseCompileContextSource] 是接口），不碰 Android 类。
 */
class ModImportControllerTest {

    // ------------------------------------------------------------------
    // 夹具：mini 侧车（A 组函数的元数据）+ 合成 base 计数 + 临时 mods 目录
    // ------------------------------------------------------------------

    /**
     * mini base 的侧车：函数表（A_ONE/A_TWO/A_SUM/A_DEF）+ method-types（A_SUM 是
     * `#FUNCTION` 整型方法）。与 core-vm `PatchCompilerTest.compileBase` 同源口径。
     */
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

    /** 合成 base 基线计数（装载端只要六个读数自洽即可；真值由端到端用例从 baseProgram 取）。 */
    private fun miniBaseCounts(): PatchCompiler.BaseCounts =
        PatchCompiler.BaseCounts(
            instructionCount = 4000,
            functionCount = 4,
            statementCount = 100,
            stringCount = 10,
            longCount = 5,
            exprCount = 20,
        )

    /** 不引用 base 池条目/用户变量的补丁源（符号面只要 A_ONE 在函数表里）。 */
    private val patchSource = """
        @B_HELLO
        CALL A_ONE(3)
        PRINTL HELLO_PATCH
        RETURN 0
    """.trimIndent() + "\n"

    private fun contextOf(
        metadata: BootMetadata = miniMetadata(),
        counts: PatchCompiler.BaseCounts = miniBaseCounts(),
        sha: String = BASE_SHA,
    ): BaseCompileContext = BaseCompileContext(metadata, counts, sha, csvDir = null)

    private fun controllerIn(tmp: File, context: BaseCompileContext): ModImportController =
        ModImportController(
            modStore = ModStore(File(tmp, "mods")),
            baseSource = { context },
            gameRoot = tmp,
        )

    // ------------------------------------------------------------------
    // 判据 1：编译成功落盘 .patch（含 C5↔C4 装载口径对齐）
    // ------------------------------------------------------------------

    @Test
    fun `编译成功——源留档且产物为 erbm 容器与 manifest 并能读回`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("KOJO_PATCH.ERB", patchSource.toByteArray(Charsets.UTF_8))))

        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("导入应成功，实为 $outcome")
        val packageId = controller.packageIdFor(listOf("KOJO_PATCH.ERB"))
        assertEquals("$packageId.erbm", detail.patchFileName)
        assertEquals("补丁只定义 B_HELLO 一个函数", 1, detail.functionCount)
        assertEquals("B_HELLO", detail.entryFunction)
        assertEquals(listOf("KOJO_PATCH.ERB"), detail.sourceFileNames)

        val mods = File(tmp, "mods")
        assertTrue("源 .ERB 应留档在 mods", File(mods, "KOJO_PATCH.ERB").isFile)
        val rt2 = File(mods, "rt2")
        val sources = File(rt2, "$packageId.sources")
        assertTrue("provenance 侧车应随产物落盘", sources.isFile)
        assertEquals("provenance 逐行记留档源（末尾换行）", "KOJO_PATCH.ERB\n", sources.readText(Charsets.UTF_8))
        val module = ErbModuleContainer.decode(File(rt2, "$packageId.erbm").readBytes())
        assertEquals(packageId, module.packageId)
        assertEquals("零基线模块", 0, module.program.functionBase)
        assertEquals(listOf("B_HELLO"), module.functions.map { it.key })
        val descriptor = ManifestCodec.decode(File(rt2, "$packageId.manifest").readBytes())
        assertEquals(packageId, descriptor.packageId)
        assertEquals("跨 base 调用进导入表", listOf("A_ONE"), descriptor.externalCalls)
        assertFalse("并集补丁必须退役", File(mods, ModImportController.UNION_PATCH_NAME).exists())
    }

    @Test
    fun `provenance 记录留档源且 GC 判定源在场整套保留`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("KOJO_PATCH.ERB", patchSource.toByteArray(Charsets.UTF_8))))
        assertTrue("导入应成功，实为 $outcome", outcome is ModImportOutcome.Imported)

        val packageId = controller.packageIdFor(listOf("KOJO_PATCH.ERB"))
        val mods = File(tmp, "mods")
        val rt2 = File(mods, "rt2")
        assertEquals(
            "provenance 读回 = 本次留档源（排序口径与 packageIdFor 同源）",
            listOf("KOJO_PATCH.ERB"),
            ModPackageInventory.storedSourceNames(rt2, packageId),
        )

        ModPackageInventory.gcOrphans(rt2, mods)

        // 非代码包的真实导入产物五件俱全（见 importedArtifactNames）；`.codeid` 只属代码包。
        for (name in importedArtifactNames(packageId)) {
            assertTrue("源仍在 mods/ ⇒ $name 不得被 GC", File(rt2, name).isFile)
        }
        assertFalse(
            "普通口上包不得产生代码身份侧车",
            File(rt2, packageId + ModPackageInventory.CODE_ID_EXTENSION).exists(),
        )
    }

    @Test
    fun `端到端——导入产物经模块链装配可达新增函数且旧补丁装载器为空`() {
        val tmp = tempDir()
        val baseProgram = compileMiniBase()
        val counts = PatchCompiler.BaseCounts(
            instructionCount = baseProgram.instructionCount,
            functionCount = baseProgram.functions.size,
            statementCount = baseProgram.statementCount,
            stringCount = baseProgram.stringCount,
            longCount = baseProgram.constantCount,
            exprCount = baseProgram.exprCount,
        )
        val controller = controllerIn(tmp, contextOf(counts = counts))
        val outcome = controller.import(listOf(PickedModFile("KOJO_PATCH.ERB", patchSource.toByteArray(Charsets.UTF_8))))
        assertTrue("导入应成功，实为 $outcome", outcome is ModImportOutcome.Imported)

        // 生产装配路：磁盘容器 + manifest → ModChainAssembler → plan；新增函数在链接产物里。
        val packageId = controller.packageIdFor(listOf("KOJO_PATCH.ERB"))
        val rt2 = File(File(tmp, "mods"), "rt2")
        val module = ErbModuleContainer.decode(File(rt2, "$packageId.erbm").readBytes())
        val descriptor = ManifestCodec.decode(File(rt2, "$packageId.manifest").readBytes())
        val baseMetas = miniMetadata().functions.take(baseProgram.functions.size)
        val chain = ModChainAssembler.assemble(
            listOf(ManifestSource("$packageId.manifest", ManifestCodec.encode(descriptor))),
            listOf(module.toCompiledModule()),
            baseProgram,
            baseMetas,
        )
        val plan = ModChainRuntimePlan.of(chain)
            ?: throw AssertionError("容器在场必须走非旁路装配")
        assertTrue(
            "模块新增函数必须进入链接产物",
            plan.program.functions.any { it.name == "B_HELLO" },
        )

        // 旧轨：mods 根不再有 .patch，ModPatchLoader 装载为空（运行期单管线）。
        val loaded = ModPatchLoader.load(File(tmp, "mods").toPath(), baseProgram, BASE_SHA)
        assertFalse("无补丁不应触发回退", loaded.rolledBack)
        assertEquals(0, loaded.loadedPatches.size)
    }

    // ------------------------------------------------------------------
    // 判据 2：I6 失败文案含文件:行
    // ------------------------------------------------------------------

    @Test
    fun `KI-GLOBAL-DIM——函数外全局 DIM 补丁导入成功且落产物（旧 I6 二反转）`() {
        // 2026-11-26 改判：因幡帝包 ERH 头文件的函数外全局 `#DIM` 是 PC 原版正道，
        // 不再整包拒（CONTRACT-KI-GLOBAL-DIM.md）。旧用例断言 Failed(COMPILE) 已反转。
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val src = "#DIM G_BIG, 5\n\n@B_GLOBAL\nRETURN 0\n"
        val outcome = controller.import(listOf(PickedModFile("KOJO_GLOBAL.ERB", src.toByteArray(Charsets.UTF_8))))

        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("函数外全局 #DIM 应放行导入，实为 $outcome")
        val packageId = controller.packageIdFor(listOf("KOJO_GLOBAL.ERB"))
        val rt2 = File(File(tmp, "mods"), "rt2")
        assertTrue("补丁产物必须落盘", File(rt2, "$packageId.erbm").isFile)
        // 全局 #DIM 必须随 manifest 落到 descriptor.globalDims（运行期 declare 的输入）。
        val descriptor = ManifestCodec.decode(File(rt2, "$packageId.manifest").readBytes())
        assertTrue(
            "函数外全局 #DIM 必须进 manifest.globalDims，实际: ${descriptor.globalDims}",
            descriptor.globalDims.any {
                it.name.equals("G_BIG", ignoreCase = true) && it.dims.contentEquals(intArrayOf(5))
            },
        )
    }

    @Test
    fun `KI-GLOBAL-DIM——SAVEDATA与CONST全局声明随manifest保真（因幡帝包形态）`() {
        // 因幡帝海外版 V8 的 ERH 头文件形态：#DIM CONST + #DIMS SAVEDATA + #DIMS 普通串变量。
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val src = """
            #DIM CONST K53C_TEST = 42
            #DIMS SAVEDATA K53_CHILD_PERSONALITY, 4
            #DIMS K53_2_接触部位
            @B_KOJO
            RETURN 0
        """.trimIndent() + "\n"
        val outcome = controller.import(listOf(PickedModFile("K53_DIM.ERB", src.toByteArray(Charsets.UTF_8))))
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("因幡帝形态的全局 DIM 声明应放行，实为 $outcome")
        val packageId = controller.packageIdFor(listOf("K53_DIM.ERB"))
        val descriptor = ManifestCodec.decode(
            File(File(File(tmp, "mods"), "rt2"), "$packageId.manifest").readBytes(),
        )
        assertTrue(
            "SAVEDATA 全局串变量必须保真进 globalDims：${descriptor.globalDims}",
            descriptor.globalDims.any {
                it.name.equals("K53_CHILD_PERSONALITY", ignoreCase = true) && it.isStr && it.isSavedata
            },
        )
        assertTrue(
            "普通全局串变量必须保真：${descriptor.globalDims}",
            descriptor.globalDims.any { it.name == "K53_2_接触部位" && it.isStr },
        )
        assertTrue(
            "CONST 声明也要带进 globalDims 供对账：${descriptor.globalDims}",
            descriptor.globalDims.any { it.name.equals("K53C_TEST", ignoreCase = true) && it.isConst },
        )
    }

    @Test
    fun `KI-GLOBAL-DIM——函数内全局侧 DIM 仍编译期拒绝且文案含文件与行号`() {
        // 函数内 GLOBAL/SAVEDATA/CHARADATA 仍是原版装载错误（UserDefinedVariableData.cs:171-175），
        // 不随本波放宽。保留一条真失败夹具，供失败面（I5/I7）继续可测。
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val badSource = "@B_GLOBAL\n#DIM GLOBAL G_SIDE, 1\nRETURN 0\n"
        val outcome = controller.import(listOf(PickedModFile("KOJO_BAD.ERB", badSource.toByteArray(Charsets.UTF_8))))

        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("函数内 GLOBAL #DIM 必须被拒绝，实为 $outcome")
        assertEquals(ModImportFailureKind.COMPILE, failed.kind)
        assertTrue(
            "错误文案必须带文件名（I7 可定位）：${failed.message}",
            failed.message.contains("KOJO_BAD.ERB"),
        )
        assertTrue(
            "错误文案必须带人读行号：${failed.message}",
            failed.message.contains(":2") || failed.message.contains("第 2 行") || failed.message.contains("行:2"),
        )
        val packageId = controller.packageIdFor(listOf("KOJO_BAD.ERB"))
        assertTrue("拒绝的补丁不落产物（I5）", !File(File(File(tmp, "mods"), "rt2"), "$packageId.erbm").exists())
    }

    @Test
    fun `KI-2 补丁定义 base 已有同名函数不再拒绝_按覆盖装载导入成功`() {
        // 2026-11-23 KI 改判（BOARD KI-2）：撞 base 同名不再编译期拒绝（原 I6-② 反转），
        // 端到端导入成功落盘；覆盖告警随导入结果 parseWarnings 呈现。
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val dupSource = "@A_ONE\nRETURN 0\n"
        val outcome = controller.import(listOf(PickedModFile("KOJO_DUP.ERB", dupSource.toByteArray(Charsets.UTF_8))))
        val imported = outcome as? ModImportOutcome.Imported
            ?: throw AssertionError("撞名包必须导入成功，实为 $outcome")
        // 步骤 5 覆盖告警受玩家配置门控（DUPLICATED FUNCTIONS WARNING 缺省上下文 = 关）；
        // 降级清单告警（ABI 未校验）不受门控，禁静默 —— 两条断言分别钉住。
        val warnings = imported.detail.parseWarnings
        assertTrue(
            "降级清单告警点名 ABI 未校验：${warnings}",
            warnings.any { it.contains("A_ONE") && it.contains("ABI 未校验") },
        )
    }

    @Test
    fun `重复定义告警按配置门控——DUPLICATED FUNCTIONS WARNING 关时零告警开时一条`() {
        // U8-② / L26：设备侧预扫必须读玩家的 `DUPLICATED FUNCTIONS WARNING`（原版门 =
        // `!label.IsEvent && Config.WarnNormalFunctionOverloading`，spec: ErbLoader.cs:466；
        // 键缺省 false，spec: ConfigData.cs:99）。出厂 emuera.config 第 48 行 = YES
        // ⇒ 行为不变；关掉后导入报告不再刷同名覆盖告警（覆盖语义照旧后定义者生效）。
        val dupSource = "@B_ONE\nPRINTL FIRST\nRETURN 0\n\n@B_ONE\nPRINTL SECOND\nRETURN 0\n"

        fun importWithConfig(configText: String?): ModImportOutcome.Imported {
            val tmp = tempDir()
            if (configText != null) File(tmp, "emuera.config").writeText(configText, Charsets.UTF_8)
            val outcome = controllerIn(tmp, contextOf())
                .import(listOf(PickedModFile("DUP_PATCH.ERB", dupSource.toByteArray(Charsets.UTF_8))))
            return outcome as? ModImportOutcome.Imported
                ?: throw AssertionError("同名覆盖导入应成功，实为 $outcome")
        }

        val off = importWithConfig("DUPLICATED FUNCTIONS WARNING:NO\n")
        assertTrue(
            "关掉开关后同名覆盖必须零告警，实际: ${off.detail.parseWarnings}",
            off.detail.parseWarnings.none { it.contains("后定义者生效") },
        )
        assertEquals("覆盖语义不变：只留后定义者一个函数", 1, off.detail.functionCount)

        val on = importWithConfig("DUPLICATED FUNCTIONS WARNING:YES\n")
        assertTrue(
            "开启时同批源必须出一条同名覆盖告警，实际: ${on.detail.parseWarnings}",
            on.detail.parseWarnings.any { it.contains("B_ONE") && it.contains("后定义者生效") },
        )
        assertEquals(1, on.detail.functionCount)

        // 缺 emuera.config ⇒ 配置链按缺省 NO（spec: ConfigData.cs:99）⇒ 静默：
        // 证明读的是配置链本身而不是硬编码。
        val absent = importWithConfig(null)
        assertTrue(
            "无配置文件时按缺省 NO 静默，实际: ${absent.detail.parseWarnings}",
            absent.detail.parseWarnings.none { it.contains("后定义者生效") },
        )
    }

    @Test
    fun `空补丁——没有函数定义时明确拒绝`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("EMPTY.ERB", "; 只有注释\n".toByteArray(Charsets.UTF_8))))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("无函数补丁必须被拒绝，实为 $outcome")
        assertEquals(ModImportFailureKind.COMPILE, failed.kind)
        assertFalse(File(File(tmp, "mods"), "EMPTY.patch").exists())
    }

    // ------------------------------------------------------------------
    // 判据 3：存储失败
    // ------------------------------------------------------------------

    @Test
    fun `存储失败——非法文件名折成 STORAGE 态且产物不落盘`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // SAF 的 DISPLAY_NAME 理论上不含分隔符，但名字面校验是 ModStore 的合同：防呆闸要红。
        val outcome = controller.import(listOf(PickedModFile("bad/name.ERB", patchSource.toByteArray(Charsets.UTF_8))))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("非法文件名必须被拒，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertFalse(File(tmp, "mods").isDirectory && File(File(tmp, "mods"), "bad_name.patch").exists())
    }

    @Test
    fun `存储失败——空字节被 ModStore 拒收`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("EMPTY.ERB", ByteArray(0))))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("空文件必须被拒，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
    }

    @Test
    fun `源面预算——20 MiB 纯源包被源预算拒，文案是源超限而非整包超限`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 三个文件（7+7+6 MiB）而不是一个超大文件：单条目闸（8 MiB）与整包闸（64 MiB）都必须放行，
        // 只剩源面预算（16 MiB）能拦——测的正是「其他两道闸都管不住」的那条 OOM 路径。
        val sizes = listOf(7, 7, 6).map { it * 1024 * 1024 }
        val total = ModImportLimits.totalBytesOf(sizes)
        assertTrue(
            "前提：合计 $total 必须超过源预算 ${ModImportLimits.SOURCE_TOTAL_BYTES}",
            total > ModImportLimits.SOURCE_TOTAL_BYTES,
        )
        assertTrue(
            "前提：单条目必须都在 8 MiB 闸内",
            sizes.all { it.toLong() <= ModZipGuard.MAX_ENTRY_BYTES },
        )
        assertTrue(
            "前提：合计必须不越过整包闸，否则被整包闸先拦、测不到源预算",
            total <= ModImportLimits.ARCHIVE_TOTAL_BYTES,
        )

        val picked = sizes.mapIndexed { i, bytes -> PickedModFile("BIG_$i.ERB", ByteArray(bytes) { 120.toByte() }) }
        val failed = controller.import(picked) as? ModImportOutcome.Failed
            ?: throw AssertionError("20 MiB 纯源包必须被源预算拒")

        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertTrue("文案必须点明「源文件合计」：${failed.message}", failed.message.contains("源文件合计"))
        assertTrue("文案必须点明「源面上限」：${failed.message}", failed.message.contains("源面上限"))
        assertFalse(
            "不得误报成整包超限（那是解包总闸的文案，会把玩家引去缩包而不是拆源）",
            failed.message.contains("整包解压后超过上限"),
        )
        assertFalse("拒绝发生在落盘之前，盘上零残留", File(File(tmp, "mods"), "BIG_0.ERB").exists())
    }

    // ------------------------------------------------------------------
    // 判据 4：排序与扩展名口径
    // ------------------------------------------------------------------

    @Test
    fun `多文件按文件名序排序（ASCII 折叠、locale 无关）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val sorted = controller.sortSourceFiles(
            listOf(
                PickedModFile("B_WORLD.ERB", "x".toByteArray()),
                PickedModFile("a_hello.ERB", "x".toByteArray()),
                PickedModFile("C.ERB", "x".toByteArray()),
            ),
        )
        assertEquals(listOf("a_hello.ERB", "B_WORLD.ERB", "C.ERB"), sorted.map { it.displayName })
    }

    @Test
    fun `包身份稳定派生——同集合重导同名替换、异集合并存两包`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        fun importOne(name: String, source: String): ImportedPatchDetail {
            val outcome = controllerIn(tmp, contextOf())
                .import(listOf(PickedModFile(name, source.toByteArray(Charsets.UTF_8))))
            return (outcome as? ModImportOutcome.Imported)?.detail
                ?: throw AssertionError("导入应成功，实为 $outcome")
        }
        val one = importOne("zz.ERB", patchSource)
        assertTrue(
            "包名 = kojo- + sha256(排序后盘名) 前 8 位：${one.patchFileName}",
            Regex("kojo-[0-9a-f]{8}\\.erbm").matches(one.patchFileName),
        )
        // 同集合重导：同 packageId、同名文件原地替换。
        val again = importOne("zz.ERB", patchSource)
        assertEquals(one.patchFileName, again.patchFileName)
        // 异集合：另一个包，与前一包并存。
        val other = importOne("yy.ERB", "@B_OTHER\nRETURN 0\n")
        assertTrue("异集合必须派生出不同 packageId", other.patchFileName != one.patchFileName)
        val rt2 = File(File(tmp, "mods"), "rt2")
        assertTrue(File(rt2, one.patchFileName).isFile)
        assertTrue(File(rt2, other.patchFileName).isFile)
        assertFalse(
            "并集补丁退役",
            File(File(tmp, "mods"), ModImportController.UNION_PATCH_NAME).exists(),
        )
    }

    @Test
    fun `扩展名判定只认装载器权威——app 侧消费点对拍零复制`() {
        // R7-D1 任务③：判定口径的唯一权威在 core-vm 的 [ModPatchLoader.hasPatchExtension]
        // （本波组长授权提为 public）；app 侧 `patchFileNamesIn` 只引用不自持。原 C5 用例
        // 的 6 条断言逐字挪家到权威函数上（零放宽），消费行为另见下一条用例。
        assertTrue(ModPatchLoader.hasPatchExtension("a.patch"))
        assertTrue(ModPatchLoader.hasPatchExtension("a.PATCH"))
        assertTrue(ModPatchLoader.hasPatchExtension("a.Patch"))
        assertFalse(ModPatchLoader.hasPatchExtension("a.patchx"))
        assertFalse(ModPatchLoader.hasPatchExtension("patch"))
        assertFalse("裸扩展名 = 隐藏文件，装载器扫描口径跳过它", ModPatchLoader.hasPatchExtension(".patch"))
    }

    @Test
    fun `patchFileNamesIn 按装载器权威判定过滤补丁候选`() {
        val tmp = tempDir()
        val mods = File(tmp, "mods").apply { mkdirs() }
        for (name in listOf("a.patch", "b.PATCH", "c.Patch", "d.patchx", "patch", ".patch", "e.ERB")) {
            File(mods, name).writeBytes(byteArrayOf(1))
        }
        val controller = controllerIn(tmp, contextOf())
        // 大小写不敏感的补丁候选进清单（文件名序），其余扩展名被权威判定挡掉。
        // 列目录口径（File API、不滤隐藏名）是 app 侧静态清单的既有行为，本用例只钉
        // 「过滤判定来自 ModPatchLoader」这一件事。
        assertEquals(listOf("a.patch", "b.PATCH", "c.Patch"), controller.patchFileNamesIn(mods))
    }

    @Test
    fun `入口函数预扫取首个函数头（与编译器函数名口径同源）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        assertEquals("B_HELLO", controller.firstFunctionNameOf(patchSource))
        assertEquals("BAR", controller.firstFunctionNameOf("前置行\n@BAR(N)\n"))
        assertNull(controller.firstFunctionNameOf("; 注释\nPRINTL 行首星号不算\n"))
    }

    /**
     * 4.981 浮点面灌进补丁符号表（导入链的解析面）：
     * * 全局 `#DIMF` ⇒ 名字类型必须是 FLOAT（旧实现 `if (isStr) STR else INT` 把浮点声明
     *   折成整型 ⇒ 补丁里读写它落整型列，静默错值；全量侧同判据是 CorpusScan.kt:242）。
     * * base `#FUNCTIONF` ⇒ `method-types` 段只有三态的 UNKNOWN（浮点位不落那张表），
     *   但 `function` 段逐条带 `returnsFloat`；不补声明时表达式位 `F()` 按整型解析，
     *   运行期按整型读浮点返回（恒 0）。
     */
    @Test
    fun `浮点声明与浮点方法灌进补丁符号表`() {
        val tmp = tempDir()
        val meta = BootMetadata(
            functions = listOf(
                FuncMeta(
                    index = 0, key = "A_RATE", name = "A_RATE", isMethod = true,
                    returnsFloat = true, floatLocalSize = 12, defIndex = 0, position = "mini.ERB:1",
                ),
            ),
            methodTypes = mapOf("A_RATE" to BootMetadata.MethodType.UNKNOWN),
            globalDims = listOf(
                BootMetadata.RawDim("#DIMF 倍率 = 0.0", "mini.ERB", 3),
                BootMetadata.RawDim("#DIMS 名字", "mini.ERB", 4),
            ),
        )
        val controller = controllerIn(tmp, contextOf(metadata = meta))
        val sym = controller.buildPatchSymbolTable(meta, null).table
        assertEquals("全局 #DIMF 必须灌成浮点名", OperandType.FLOAT, sym.resolveVariable("倍率", null)?.operandType)
        assertEquals("#DIMS 不受影响", OperandType.STR, sym.resolveVariable("名字", null)?.operandType)
        assertEquals("base #FUNCTIONF 必须灌成浮点方法", OperandType.FLOAT, sym.resolveFunction("A_RATE"))
    }

    // ------------------------------------------------------------------
    // 判据 8（B4）：[SKIPSTART]/[SKIPEND]——预扫与编译器状态机同口径（ErbPreprocessor，
    // spec: ErbLoader.cs:25-181）。实测原型：群友整合包排序第一文件全文件在 SKIPSTART 块内。
    // ------------------------------------------------------------------

    @Test
    fun `预扫——全文件 SKIPSTART 返回 null`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        assertNull(controller.firstFunctionNameOf("[SKIPSTART]\n@GHOST\n[SKIPEND]\n"))
        // 未闭合（SKIPSTART 无 SKIPEND）：禁用持续到文件尾（spec: ErbLoader.cs:169-180
        // 只 Warn 不复位），整文件无可用函数头
        assertNull(controller.firstFunctionNameOf("[SKIPSTART]\n@GHOST\n"))
    }

    @Test
    fun `预扫——SKIPEND 之后的函数头可用且取块外首个`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        assertEquals("BAZ", controller.firstFunctionNameOf("[SKIPSTART]\n@BAR\n[SKIPEND]\n@BAZ\n"))
        assertEquals("块内多函数只跳块内", "BAZ", controller.firstFunctionNameOf("[SKIPSTART]\n@A\n@B\n[SKIPEND]\n@BAZ\n@C\n"))
    }

    @Test
    fun `预扫——重复 SKIPSTART 不嵌套（原版 DuplicateSkipstart 忽略）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 第二个 [SKIPSTART] 被忽略 ⇒ 第一个 [SKIPEND] 即闭块；第二个 [SKIPEND] 无配对
        // （原版 UnexpectedSkipend 忽略）⇒ @B 可用。口径 spec: ErbLoader.cs:43-60/127-141。
        assertEquals("B", controller.firstFunctionNameOf("[SKIPSTART]\n[SKIPSTART]\n@A\n[SKIPEND]\n[SKIPEND]\n@B\n"))
    }

    @Test
    fun `预扫——无配对的 SKIPEND 不改状态`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        assertEquals("A", controller.firstFunctionNameOf("[SKIPEND]\n@A\n"))
    }

    @Test
    fun `预扫——大小写与前导空白容忍、注释行跳过`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        assertEquals("B", controller.firstFunctionNameOf("  [skipstart]\n@A\n\t[SKIPEND]\n@B\n"))
        assertEquals("BAR", controller.firstFunctionNameOf(";@FOO\n@BAR\n"))
    }

    @Test
    fun `entry 回退——首个源整文件被 SKIPSTART 跳过时取下一个源的函数头`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(
            listOf(
                PickedModFile("A_IMAGE.ERB", "[SKIPSTART]\n@GHOST\n[SKIPEND]\n".toByteArray(Charsets.UTF_8)),
                PickedModFile("B_KOJO.ERB", patchSource.toByteArray(Charsets.UTF_8)),
            ),
        )
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("entry 应跨源回退到 B_KOJO，实为 $outcome")
        assertEquals("B_HELLO", detail.entryFunction)
    }

    @Test
    fun `entry 回退——全部源都没有可用函数头时报 COMPILE`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(
            listOf(
                PickedModFile("A_IMAGE.ERB", "[SKIPSTART]\n@GHOST\n".toByteArray(Charsets.UTF_8)),
                PickedModFile("B_EMPTY.ERB", "; 全是注释\n".toByteArray(Charsets.UTF_8)),
            ),
        )
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("无可用函数头必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.COMPILE, failed.kind)
        assertTrue("文案要点名源数：${failed.message}", failed.message.contains("2 个源文件"))
    }

    // ------------------------------------------------------------------
    // 判据 5：源文本解码（严格 UTF-8 → CP932 回落，2026-11 zip/SJIS 导入路）
    // ------------------------------------------------------------------

    /**
     * CP932 特有字符钉子（断言口径照抄 platform 的 MacroFileTest 先例）：
     * 0x8740 ⇒ U+2460 是 NEC 扩展行的 windows-31j 映射，JDK 裸 `Shift_JIS` 解不动它；
     * 0x815C ⇒ U+2015（CP932）而非 U+2014（Shift_JIS）。语义权威 `EncodingHandler.cs:37-40`。
     */
    @Test
    fun `解码口——SJIS 字节回落 CP932 且含 NEC 扩展区`() {
        assertEquals(
            "グループ0:あい",
            ModSourceCodec.decode("グループ0:あい".toByteArray(Charset.forName("windows-31j"))),
        )
        assertEquals(
            "0x8740 ⇒ U+2460（①，NEC 扩展行；JDK Shift_JIS 解不动）",
            "\u2460",
            ModSourceCodec.decode(byteArrayOf(0x87.toByte(), 0x40)),
        )
        assertEquals(
            "0x815C ⇒ U+2015（CP932；JDK Shift_JIS 给 U+2014）",
            "\u2015",
            ModSourceCodec.decode(byteArrayOf(0x81.toByte(), 0x5C.toByte())),
        )
    }

    @Test
    fun `解码口——合法 UTF-8 严格通过不回落`() {
        assertEquals("PRINTFORM 口上\n", ModSourceCodec.decode("PRINTFORM 口上\n".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `解码口——PickedModFile 的 text 走同一口且函数头可预扫`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val sjis = "@B_HELLO\nPRINTL テスト\u2460\nRETURN 0\n".toByteArray(Charset.forName("windows-31j"))
        val picked = PickedModFile("KOJO.ERB", sjis)
        assertTrue("①（0x8740）按 CP932 解出而非 U+FFFD", picked.text.contains("\u2460"))
        assertEquals("B_HELLO", controller.firstFunctionNameOf(picked.text))
    }

    // ------------------------------------------------------------------
    // 判据 6：zip 整包导入（解包 / 排序 / 落盘名 / 失败面）
    // ------------------------------------------------------------------

    /** 构造 zip 字节（条目按入参顺序写入；目录层级直接写在条目名里）。 */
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

    @Test
    fun `zip 导入——解出 ERB 与 ERH 条目、跳过其余、排序落盘`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf(
            "B_SECOND.ERB" to patchSource.toByteArray(Charsets.UTF_8),
            "A_FIRST.ERB" to "@B_A\nCALL A_ONE(1)\nRETURN 0\n".toByteArray(Charsets.UTF_8),
            "readme.txt" to "说明不是源".toByteArray(Charsets.UTF_8),
            "sub/HEADER.ERH" to "; 头文件当普通源送编译（ERH 语义归 PatchCompiler 车道）".toByteArray(Charsets.UTF_8),
        )
        val outcome = controller.import(listOf(PickedModFile("kojo_v2.ZIP", zip)))
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("zip 导入应成功，实为 $outcome")
        // 条目名如实列出（含 zip 内相对路径），txt 跳过；文件名序 = compareNames 对路径串口径。
        assertEquals(listOf("A_FIRST.ERB", "B_SECOND.ERB", "sub/HEADER.ERH"), detail.sourceFileNames)
        // 落盘留档 = 主名（切掉 zip 内目录层级），产物名取装载序首个源的主名。
        val mods = File(tmp, "mods")
        assertTrue(File(mods, "A_FIRST.ERB").isFile)
        assertTrue(File(mods, "HEADER.ERH").isFile)
        assertFalse("readme.txt 不落盘", File(mods, "readme.txt").exists())
        assertTrue(File(File(mods, "rt2"), detail.patchFileName).isFile)
        assertTrue(File(File(mods, "rt2"), detail.patchFileName.removeSuffix(".erbm") + ".manifest").isFile)
        assertFalse("并集补丁退役", File(mods, ModImportController.UNION_PATCH_NAME).exists())
    }

    @Test
    fun `zip 导入——SJIS 条目内容按 CP932 解码可编译`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 0x87 0x40 是非法 UTF-8 序列 ⇒ 必须回落 CP932；裸 Shift_JIS 会把它解成 U+FFFD。
        val zip = zipOf(
            "KOJO.ERB" to "@B_HELLO\nPRINTL テスト①\nCALL A_ONE(3)\nRETURN 0\n"
                .toByteArray(Charset.forName("windows-31j")),
        )
        val entries = ModZip.unpack(zip)
        assertEquals(1, entries.size)
        assertTrue("内容含 ①（0x8740 ⇒ U+2460）", entries[0].bytes.let { PickedModFile("x.ERB", it).text.contains("\u2460") })
        val outcome = controller.import(listOf(PickedModFile("sjis.zip", zip)))
        assertTrue("SJIS 源应成功导入，实为 $outcome", outcome is ModImportOutcome.Imported)
    }

    @Test
    fun `zip 导入——坏 zip 折成 STORAGE 明确报错`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("broken.zip", "这不是 zip 字节".toByteArray(Charsets.UTF_8))))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("坏 zip 必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertTrue("文案要点名 zip：${failed.message}", failed.message.contains("broken.zip"))
        assertFalse("失败不落产物（I5）", File(tmp, "mods").isDirectory && File(File(tmp, "mods"), "broken.patch").exists())
    }

    @Test
    fun `zip 导入——只置本地头加密位、中央目录没声明 ⇒ 认不出加密族仍折 STORAGE`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 手术置位 ZIP APPNOTE §4.3.7 的 general purpose bit 0（加密位）：
        // local file header 的布局是 signature(4) + version(2) + flags(2)，flags 在 offset 6 小端。
        // 注意这里**只改本地头**、中央目录照旧声明「未加密」——[ModZipCrypto.inspect] 以中央
        // 目录为准，认不出加密族 ⇒ 走原来那条「解包失败」面。真加密包的三态见下面三条用例。
        val zip = zipOf("KOJO.ERB" to patchSource.toByteArray(Charsets.UTF_8)).copyOf()
        zip[6] = (zip[6].toInt() or 0x01).toByte()
        val outcome = controller.import(listOf(PickedModFile("locked.zip", zip)))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("加密 zip 必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertTrue("文案要点名 zip：${failed.message}", failed.message.contains("locked.zip"))
    }

    // ------------------------------------------------------------------
    // 加密 zip 三态（KI-ZIP-PWD）：无密码 / 密码错 / 密码对
    // 夹具 = 7-Zip 产的 AES-256 包（见 ModZipCryptoTest 的说明：真工具产物，非自造加密器）
    // ------------------------------------------------------------------

    private fun encryptedFixture(): ByteArray {
        val stream = javaClass.getResourceAsStream("/zipcrypto/aes256.zip")
            ?: throw AssertionError("缺夹具 aes256.zip")
        return stream.use { it.readBytes() }
    }

    @Test
    fun `zip 导入——加密包没给密码时单列 PASSWORD 类并点名 zip`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("kojo-locked.zip", encryptedFixture())))
        val failed = outcome as? ModImportOutcome.Failed ?: throw AssertionError("无密码必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.PASSWORD, failed.kind)
        assertTrue("文案要点名 zip：${failed.message}", failed.message.contains("kojo-locked.zip"))
        assertTrue("文案要说明需要密码：${failed.message}", failed.message.contains("密码"))
        assertFalse("失败不落产物（I5）", File(tmp, "mods/rt2").listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun `zip 导入——密码不对仍是 PASSWORD 类，但文案换成「密码不对」`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(
            listOf(PickedModFile("kojo-locked.zip", encryptedFixture())),
            password = "definitely-wrong",
        )
        val failed = outcome as? ModImportOutcome.Failed ?: throw AssertionError("密码错必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.PASSWORD, failed.kind)
        assertTrue("文案要点名「密码不对」：${failed.message}", failed.message.contains("密码不对"))
        assertTrue("文案要点名加密族（玩家好回去核对发布帖）：${failed.message}", failed.message.contains("AES-256"))
    }

    @Test
    fun `zip 导入——密码对上就一路到 Imported（解密→解包→编译→落盘）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(
            listOf(PickedModFile("kojo-locked.zip", encryptedFixture())),
            password = "gege1234",
        )
        val imported = outcome as? ModImportOutcome.Imported ?: throw AssertionError("密码对必须导入成功，实为 $outcome")
        assertEquals("夹具里唯一的 ERB 条目", listOf("M_KOJO_K99_CRYPTO.ERB"), imported.detail.sourceFileNames)
        assertTrue("产物要真落盘", File(tmp, "mods/rt2/${imported.detail.patchFileName}").isFile)
    }

    @Test
    fun `zip 导入——没有 ERB 与 ERH 条目的 zip 折成 STORAGE`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf(
            "readme.txt" to "x".toByteArray(Charsets.UTF_8),
            "data.csv" to "y".toByteArray(Charsets.UTF_8),
        )
        val outcome = controller.import(listOf(PickedModFile("empty_pack.zip", zip)))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("无源条目必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
    }

    // ------------------------------------------------------------------
    // 非 zip 容器（KI-ARCHIVE-GUIDE）：识别 + 指路，不解包
    // ------------------------------------------------------------------

    /** RAR5 的魔数前 8 字节（[ModArchiveFormats] 只按扩展名判，内容是什么在这里不重要）。 */
    private fun rarMagic(): ByteArray = "Rar!\u001a\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1)

    @Test
    fun `非 zip 容器——选区只有 rar 时单列 ARCHIVE 并点名容器族与文件`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("kojo_v2.rar", rarMagic())))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("RAR 不该走编译链，实为 $outcome")
        assertEquals(ModImportFailureKind.ARCHIVE, failed.kind)
        assertTrue("文案要点名文件：${failed.message}", failed.message.contains("kojo_v2.rar"))
        assertTrue("文案要点名容器族：${failed.message}", failed.message.contains("RAR"))
        assertFalse(
            "识别阶段就失败 ⇒ 盘上零产物（不写源、不写 .erbm）",
            File(tmp, "mods").walkTopDown().any { it.isFile },
        )
    }

    @Test
    fun `非 zip 容器——7z 与 tar_gz 各自点名自己的族`() {
        val cases = listOf(
            "pack.7z" to "7z",
            "pack.tar.gz" to "gzip",
        )
        for ((name, label) in cases) {
            val tmp = tempDir()
            val controller = controllerIn(tmp, contextOf())
            val outcome = controller.import(listOf(PickedModFile(name, byteArrayOf(1, 2, 3))))
            val failed = outcome as? ModImportOutcome.Failed
                ?: throw AssertionError("$name 不该走编译链，实为 $outcome")
            assertEquals("$name 的失败类", ModImportFailureKind.ARCHIVE, failed.kind)
            assertTrue("$name 要报出自己的族名：${failed.message}", failed.message.contains(label))
        }
    }

    @Test
    fun `非 zip 容器——混合选择里被跳过的那只上告警，可编译源照常导入`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(
            listOf(
                PickedModFile("extra.rar", rarMagic()),
                PickedModFile("KOJO_PATCH.ERB", patchSource.toByteArray(Charsets.UTF_8)),
            ),
        )
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("有可编译源就该成功，实为 $outcome")
        assertEquals("跳过的容器不进源清单", listOf("KOJO_PATCH.ERB"), detail.sourceFileNames)
        assertTrue(
            "跳过必须留痕（不静默少一块）：${detail.parseWarnings}",
            detail.parseWarnings.any { it.contains("extra.rar") && it.contains("RAR") },
        )
    }

    @Test
    fun `非 zip 容器判据按扩展名——同样的 rar 字节改叫 ERB 不走 ARCHIVE 面`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 反向证明：闸门判的是**文件名**（玩家选中的是什么），不是魔数。改叫 .ERB 之后
        // 它按普通源进编译链，失败也只会是编译/存储，不该是「这是 RAR 压缩包」。
        val outcome = controller.import(listOf(PickedModFile("KOJO_RENAMED.ERB", rarMagic())))
        val failed = outcome as? ModImportOutcome.Failed ?: return
        assertTrue("改名后不该再报 ARCHIVE：${failed.message}", failed.kind != ModImportFailureKind.ARCHIVE)
    }

    /**
     * 跨卡指路（2026-11）：素材包被选进「补丁（MOD）导入」卡时，报错要指向「素材导入」卡。
     * 判定口径与 [com.eratw.port.platform.storage.ResourcePackStore] 的投放合同同源（resources/sound 段、
     * 根级 BGI.csv / 背景图 / 游戏bgm，允许一层外层包裹），见 [ModZipAssetProbe.looksLikeAssetPack]。
     */
    @Test
    fun `zip 导入——素材包被选进补丁卡时指路到素材导入`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf("resources/x.webp" to byteArrayOf(1, 2, 3))
        val outcome = controller.import(listOf(PickedModFile("bg_pack.zip", zip)))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("素材包不该走编译成功路径，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertTrue(
            "文案要指路到素材导入卡：${failed.message}",
            failed.message.contains("这看起来是素材包，请到素材导入"),
        )
        assertTrue("文案要点名 zip：${failed.message}", failed.message.contains("bg_pack.zip"))
        assertFalse(
            "指路失败不落产物（I5）",
            File(tmp, "mods").isDirectory &&
                File(File(tmp, "mods"), ModImportController.UNION_PATCH_NAME).exists(),
        )
        // 判定口径本身（素材卡投放合同同源）：resources/sound 段任意深度都算；根级与一层包裹的
        // BGI.csv / 背景图 / 游戏bgm 也算。纯文本包与坏字节不算（坏 zip 不在此分叉改写失败面）。
        assertTrue("resources 段", ModZipAssetProbe.looksLikeAssetPack(zip))
        assertTrue(
            "sound 段",
            ModZipAssetProbe.looksLikeAssetPack(zipOf("sound/游戏bgm/家/1.MP3" to byteArrayOf(9))),
        )
        assertTrue("根级 BGI.csv", ModZipAssetProbe.looksLikeAssetPack(zipOf("BGI.csv" to ByteArray(1))))
        assertTrue(
            "一层包裹的 resources",
            ModZipAssetProbe.looksLikeAssetPack(zipOf("eratw-master/resources/a.png" to ByteArray(1))),
        )
        assertTrue(
            "一层包裹的背景图",
            ModZipAssetProbe.looksLikeAssetPack(zipOf("pack/背景图/a.png" to ByteArray(1))),
        )
        assertTrue("根级游戏bgm", ModZipAssetProbe.looksLikeAssetPack(zipOf("游戏bgm/家/1.MP3" to ByteArray(1))))
    }

    @Test
    fun `zip 导入——不像素材包的非源 zip 维持旧文案`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf("readme.txt" to "说明不是源".toByteArray(Charsets.UTF_8))
        val outcome = controller.import(listOf(PickedModFile("empty_pack.zip", zip)))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("无源条目必须失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failed.kind)
        assertTrue(
            "非素材包维持旧文案（说清没有 .ERB/.ERH）：${failed.message}",
            failed.message.contains("口上 zip 里没有可导入的 .ERB/.ERH 条目"),
        )
        assertTrue("文案要点名 zip：${failed.message}", failed.message.contains("empty_pack.zip"))
        assertFalse("不得误报成素材包：${failed.message}", failed.message.contains("素材包"))
        assertFalse("纯 readme 不算素材包", ModZipAssetProbe.looksLikeAssetPack(zip))
        assertFalse("空字节不算素材包", ModZipAssetProbe.looksLikeAssetPack(ByteArray(0)))
        assertFalse(
            "坏 zip 不算素材包（不把解包失败改写成另一种失败）",
            ModZipAssetProbe.looksLikeAssetPack("这不是 zip 字节".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun `zip 导入——同名条目取先落盘并出告警，后到者不进编译`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf(
            "a/patch.ERB" to patchSource.toByteArray(Charsets.UTF_8),
            "b/patch.ERB" to "@B_LATER\nRETURN 0\n".toByteArray(Charsets.UTF_8),
        )
        val outcome = controller.import(listOf(PickedModFile("dup.zip", zip)))
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("同名取先应成功，实为 $outcome")
        // 装载序 a/patch.ERB 在前：只保留它，b/patch.ERB 跳过落盘与编译并出告警。
        assertEquals(listOf("a/patch.ERB"), detail.sourceFileNames)
        assertTrue(
            "告警要点名被跳过的条目：${detail.parseWarnings}",
            detail.parseWarnings.any { it.contains("同名源文件取先") && it.contains("b/patch.ERB") },
        )
        assertEquals(
            "落盘的是先到条目的内容",
            patchSource,
            File(File(tmp, "mods"), "patch.ERB").readText(),
        )
        assertTrue(detail.patchFileName.endsWith(".erbm"))
    }

    @Test
    fun `zip 与直选文件混合导入——合并后按文件名序`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf("B_MID.ERB" to "@B_MID\nRETURN 0\n".toByteArray(Charsets.UTF_8))
        val outcome = controller.import(
            listOf(
                PickedModFile("Z_LAST.ERB", "@B_LAST\nRETURN 0\n".toByteArray(Charsets.UTF_8)),
                PickedModFile("pack.zip", zip),
            ),
        )
        val detail = (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("混合导入应成功，实为 $outcome")
        assertEquals(listOf("B_MID.ERB", "Z_LAST.ERB"), detail.sourceFileNames)
        assertTrue("产物为模块容器", detail.patchFileName.endsWith(".erbm"))
    }

    @Test
    fun `ERH 直选——过 ModStore 校验进编译面（无函数时报 COMPILE 而非 STORAGE）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val outcome = controller.import(listOf(PickedModFile("HEADER.ERH", "; 只有注释\n".toByteArray(Charsets.UTF_8))))
        val failed = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("ERH 应过存储闸、折成编译失败，实为 $outcome")
        assertEquals(ModImportFailureKind.COMPILE, failed.kind)
        // A4/A-5 改钉：旧断言钉的是「save 在 compile 前」（编译失败也把本次坏源写进留档面），
        // 语义来源是旧实现 `ModImportController.kt:348-357` 的顺序而非任何 C#/契约 —— 原版 Emuera
        // 无此 Android 留档面（新语义的契约依据 = 本群任务书 A-5「失败导入已改源面不回滚」+
        // A4「源留档纳入事务或结果页明说源已更新」）。现实现把 save 移到编译成功之后
        // （ModImportController.kt ①（后置）段）：编译失败 ⇒ 留档源一个字节未动。
        assertFalse(
            "A4：编译失败不得改留档源面（旧断言钉 save-before-compile，已按 A-5 改钉）",
            File(File(tmp, "mods"), "HEADER.ERH").isFile,
        )
    }

    @Test
    fun `zip 条目按落盘主名切名，直选文件原样`() {
        val tmp = tempDir()
        controllerIn(tmp, contextOf())
        val zipEntry = PickedModFile("sub/A.ERB", ByteArray(0), fromArchive = true)
        val winEntry = PickedModFile("""bad\B.ERB""", ByteArray(0), fromArchive = true)
        val plainFile = PickedModFile("zz.ERB", ByteArray(0))
        assertEquals("A.ERB", zipEntry.diskName)
        assertEquals("Windows 打包器的反斜杠条目同样切主名", "B.ERB", winEntry.diskName)
        assertEquals("普通文件不切名", "zz.ERB", plainFile.diskName)
        // zip 条目的 displayName 保留相对路径（编译报错定位用），落盘只用主名。
        assertEquals("sub/A.ERB", zipEntry.displayName)
    }

    @Test
    fun `二次导入=独立成包，旧 per-import 产物与并集补丁被清理`() {
        // M2-4 裁定 2：每次导入独立成包（不再并集重编）；旧版产物（<源主名>.patch 与
        // kojo-imports.patch）在本链下一次导入时退役，留档源仍在（重导的根据）。
        val tmp = tempDir()
        val first = PickedModFile("K16_A.ERB", patchSource.toByteArray(Charsets.UTF_8))
        val second = PickedModFile("K16_B.ERB", "@B_TWO\nCALL A_ONE(1)\nRETURN 0\n".toByteArray(Charsets.UTF_8))
        val mods = File(tmp, "mods")
        mods.mkdirs()

        val one = controllerIn(tmp, contextOf()).import(listOf(first))
        val d1 = (one as? ModImportOutcome.Imported)?.detail ?: throw AssertionError("第一次导入应成功: $one")
        assertEquals(1, d1.functionCount)

        // 模拟旧版产物（per-import + 并集）：新实现必须清掉它们。
        File(mods, "K16_A.patch").writeBytes(byteArrayOf(0))
        File(mods, ModImportController.UNION_PATCH_NAME).writeBytes(byteArrayOf(0))
        val two = controllerIn(tmp, contextOf()).import(listOf(second))
        val d2 = (two as? ModImportOutcome.Imported)?.detail ?: throw AssertionError("第二次导入应成功: $two")
        assertEquals("本次导入独立成包（不并集重编）", 1, d2.functionCount)
        assertEquals("sourceFileNames 只列本次导入的源", listOf("K16_B.ERB"), d2.sourceFileNames)
        assertFalse("旧 per-import 产物必须清理", File(mods, "K16_A.patch").exists())
        assertFalse("并集补丁必须清理", File(mods, ModImportController.UNION_PATCH_NAME).exists())
        val rt2 = File(mods, "rt2")
        assertTrue("第一包保留（异集合并存）", File(rt2, d1.patchFileName).isFile)
        assertTrue("第二包落盘", File(rt2, d2.patchFileName).isFile)
        // 留档源仍在（可再次重编的根据）。
        assertTrue(File(mods, "K16_A.ERB").isFile && File(mods, "K16_B.ERB").isFile)
    }

    @Test
    fun `非本链产物不删——玩家手放的 patch 保留给装载侧判定`() {
        val tmp = tempDir()
        val mods = File(tmp, "mods")
        mods.mkdirs()
        val hand = File(mods, "handmade.patch")
        hand.writeBytes(byteArrayOf(1, 2, 3))
        val outcome = controllerIn(tmp, contextOf())
            .import(listOf(PickedModFile("K16_A.ERB", patchSource.toByteArray(Charsets.UTF_8))))
        assertTrue("导入应成功，实为 $outcome", outcome is ModImportOutcome.Imported)
        assertTrue("与留档源不同名的 .patch 不是本链产物，不得删除", hand.isFile)
    }

    // ------------------------------------------------------------------
    // 判据 7：真实口上包语料（群友整合包·蕾米莉亚色情特化 v1.3：54 个 .ERB / 约 12 MB /
    // 全 UTF-8 / 无 zip 无 ERH）。corpus 依赖用例：包缺失时直接 return，不产断言面
    // （与语料装载用例同口径——变量缺失不生成、也不计入 skipped）。
    // ------------------------------------------------------------------

    /** 语料根（只读）：worker 机的绝对路径；包缺失时用例体跳过。 */
    private val realPackRoot: File? =
        File("""/nonexistent/work-root\群友整合包\整合内容\蕾米莉亚色情特化v1.3""").takeIf { it.isDirectory }

    /**
     * 真实包内存 zip 化 → 导入链解包口：条目全解出、displayName = zip 内相对路径、
     * 排序对乱序输入稳定（compareNames 同输入同输出）。全 UTF-8 包走严格 UTF-8 档，
     * 不触发 CP932 回落（回落语义由判据 5 的合成字节钉子负责）。
     */
    @Test
    fun `真实语料——整包 zip 化解出全部 ERB 条目且排序稳定`() {
        val pack = realPackRoot ?: return
        val erbFiles = pack.walkTopDown()
            .filter { it.isFile && ModStore.hasErbExtension(it.name) }
            .toList()
        assertTrue("语料包应收出 .ERB（路径=${pack.absolutePath}）", erbFiles.isNotEmpty())
        val zipBytes = zipOf(
            *erbFiles.map { file ->
                pack.toPath().relativize(file.toPath()).toString().replace('\\', '/') to file.readBytes()
            }.toTypedArray(),
        )
        val entries = ModZip.unpack(zipBytes)
        assertEquals("解出条目数 = 包内 .ERB 数", erbFiles.size, entries.size)
        assertTrue("本包量级锚定（防语料被换成小样后静默失真）", entries.size >= 50)
        assertTrue("解出条目应全为 .ERB（本包无 ERH）", entries.all { ModStore.hasErbExtension(it.name) })
        // 排序稳定：乱序输入重排后逐名一致（compareNames 的确定性口径；zip 打包顺序刻意打乱）
        val canonical = entries.sortedWith { a, b -> ModStore.compareNames(a.name, b.name) }.map { it.name }
        val shuffled = entries.shuffled(java.util.Random(20261102L))
            .sortedWith { a, b -> ModStore.compareNames(a.name, b.name) }.map { it.name }
        assertEquals(canonical, shuffled)
        // PickedModFile 视角（导入链的真实输入形态）：displayName 如实、正文可解码非空。
        // 全 UTF-8 ⇒ 严格档解码成功，不应出现 U+FFFD（出现即说明回落/替换路径被误触发）。
        val picked = canonical.map { name -> entries.first { it.name == name } }
            .map { PickedModFile(it.name, it.bytes, fromArchive = true) }
        assertEquals(canonical, picked.map { it.displayName })
        assertTrue(picked.all { it.text.isNotEmpty() })
        assertTrue(picked.none { it.text.contains('\uFFFD') })
    }

    // ------------------------------------------------------------------
    // 装载端到端的 base Program（mini A 组全量编译，与 core-vm 同款夹具的精简版）
    // ------------------------------------------------------------------

    /** mini base：A_ONE/A_TWO/A_SUM，用 [ErbProgramCompiler] 全量编译（基线 0）。 */
    private fun compileMiniBase(): com.eratw.port.core.code.Program {
        val source = """
            @A_ONE
            CALL A_TWO(1)
            RETURN 0

            @A_TWO(N)
            RETURN 0

            @A_SUM
            #FUNCTION
            RETURNF 1
        """.trimIndent() + "\n"
        val sym = SymbolTable()
            .declareVariable("N", com.eratw.port.core.expr.OperandType.INT, 1)
        val parser = LineParser(sym)
        val reader = LogicalLineReader(LogicalLineReader.readAllLines(source.toByteArray(Charsets.UTF_8)), "mini.ERB")
        val groups = ArrayList<Pair<String, List<Statement>>>()
        var cur: String? = null
        val body = ArrayList<Statement>()
        while (true) {
            val line = reader.readLogicalLine() ?: break
            val stmt = parser.parseLogicalLine(line) ?: continue
            when {
                stmt is FuncLabelStmt -> {
                    if (cur != null) groups.add(cur to body.toList())
                    body.clear()
                    cur = stmt.name.uppercase()
                    body.add(stmt)
                }
                stmt is SharpStmt -> Unit
                cur != null -> body.add(stmt)
            }
        }
        if (cur != null) groups.add(cur to body.toList())
        val compiler = ErbProgramCompiler(callDefaults = emptyMap())
        val known = setOf("A_ONE", "A_TWO", "A_SUM")
        val exprCalls = ExprCallTable(
            intMethods = setOf("A_SUM"),
            nonMethodLabels = setOf("A_ONE", "A_TWO"),
        )
        for ((name, stmts) in groups) {
            val label = stmts.filterIsInstance<FuncLabelStmt>().first()
            compiler.compileFunction(
                FuncSig(name, label.paramNames.size, isMethod = name == "A_SUM", returnsStr = false, paramNames = label.paramNames),
                stmts, known, exprCalls,
            )
        }
        return compiler.build(groups.first().first)
    }

    // ------------------------------------------------------------------
    // BU（lane-upgrade）：导入时识别「新增 / 重装 / 版本变化」，并把「设置与数据保留」说清
    // ------------------------------------------------------------------

    /** 本次导入必须成功（失败把 outcome 打进断言消息，便于定位）。 */
    private fun importedDetailOf(outcome: ModImportOutcome): ImportedPatchDetail =
        (outcome as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("导入应成功，实为 $outcome")

    /** 盘上同包旧 manifest（导入前读版本的那一件）。 */
    private fun installedManifestOf(tmp: File, packageId: String): File =
        File(
            File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME),
            packageId + ModPackageInventory.MANIFEST_EXTENSION,
        )

    /** 把盘上旧 manifest 的 version 改写成指定值（模拟旧版产物 / 作者发来的未来版本号）。 */
    private fun rewriteInstalledVersion(tmp: File, packageId: String, version: String) {
        val manifest = installedManifestOf(tmp, packageId)
        val descriptor = ManifestCodec.decode(manifest.readBytes())
        manifest.writeBytes(ManifestCodec.encode(descriptor.copy(version = version)))
    }

    /**
     * [controller] 导入同源补丁（单一落盘名恒定 ⇒ 同 packageId，第二次起走「覆盖同包」）。
     */
    private fun importPatchSource(controller: ModImportController): ImportedPatchDetail =
        importedDetailOf(
            controller.import(
                listOf(PickedModFile(PATCH_DISK_NAME, patchSource.toByteArray(Charsets.UTF_8))),
            ),
        )

    /** rt2 下残留的临时 / 备份名（正常路径必须为空）。 */
    private fun rt2ResidueOf(tmp: File): List<String> =
        File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
            .list()
            ?.filter { it.contains(".tmp-") || it.contains(".bak-") }
            ?: emptyList()

    @Test
    fun `版本读数——首次安装为新增且成功页整行不出`() {
        val tmp = tempDir()
        val detail = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.FirstInstall, detail.versionChange)
        assertNull(
            "首次安装没有可比较的旧版本，成功页不应凭空多一行读数",
            detail.versionChangeSummaryLine(ModImportCopy.ZH),
        )
    }

    @Test
    fun `版本读数——同版本重导判重装并明说设置与数据保留`() {
        val tmp = tempDir()
        importPatchSource(controllerIn(tmp, contextOf()))
        val again = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.Reinstall("1"), again.versionChange)
        val zh = again.versionChangeSummaryLine(ModImportCopy.ZH)
            ?: throw AssertionError("重装必须有读数行")
        assertTrue("必须点名重装：$zh", zh.contains("重装"))
        assertTrue("必须带版本号：$zh", zh.contains("v1"))
        assertTrue("必须明说设置与数据保留：$zh", zh.contains("设置与数据保留"))
        // 三语同挂：EN/JA 档都取得到同一语义的行（措辞不再抄中文）。
        assertTrue(again.versionChangeSummaryLine(ModImportCopy.EN)!!.contains("Reinstalled"))
        assertTrue(again.versionChangeSummaryLine(ModImportCopy.JA)!!.contains("再インストール"))
    }

    @Test
    fun `版本读数——旧版本更小时原样显示 vOld 到 vNew`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        rewriteInstalledVersion(tmp, packageId, "0.9")

        val upgraded = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.Changed("0.9", "1"), upgraded.versionChange)
        val zh = upgraded.versionChangeSummaryLine(ModImportCopy.ZH)
            ?: throw AssertionError("版本变化必须有读数行")
        assertTrue("旧版本原样：$zh", zh.contains("v0.9"))
        assertTrue("新版本原样：$zh", zh.contains("v1"))
        assertTrue("必须明说设置与数据保留：$zh", zh.contains("设置与数据保留"))
    }

    @Test
    fun `版本读数——降级不拦且原样显示 v2 到 v1`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        rewriteInstalledVersion(tmp, packageId, "2.0")

        // 不发明 semver 排序：旧 2.0 → 新 1.0 与升级同形，导入必须成功（不拦回滚）。
        val downgraded = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.Changed("2.0", "1"), downgraded.versionChange)
        val zh = downgraded.versionChangeSummaryLine(ModImportCopy.ZH)
            ?: throw AssertionError("降级同样出读数行")
        assertTrue("降级也原样显示旧版本：$zh", zh.contains("v2.0"))
        assertTrue("降级也原样显示新版本：$zh", zh.contains("v1"))
    }

    @Test
    fun `版本读数——旧 manifest 缺失时按首次安装处理`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        assertTrue("删掉旧 manifest 造缺失", installedManifestOf(tmp, packageId).delete())

        val detail = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.FirstInstall, detail.versionChange)
        assertNull(detail.versionChangeSummaryLine(ModImportCopy.ZH))
    }

    @Test
    fun `版本读数——旧 manifest 坏掉时按首次安装处理且不拦导入`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        installedManifestOf(tmp, packageId).writeBytes(byteArrayOf(0, 1, 2, 3))

        // 坏 manifest 不能让新包被拒收：⑤ 落盘本来就会把旧档原地替换掉。
        val detail = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.FirstInstall, detail.versionChange)
        assertTrue("新 manifest 必须已落盘", installedManifestOf(tmp, packageId).isFile)
    }

    @Test
    fun `版本读数——新版本号缺失当重装且走无版本格式`() {
        assertEquals(ImportVersionChange.Reinstall(""), versionChangeOf("1", ""))
        assertEquals(ImportVersionChange.Reinstall(""), versionChangeOf("", ""))
        assertEquals(ImportVersionChange.Reinstall("1"), versionChangeOf("", "1"))
        val detail = ImportedPatchDetail(
            patchFileName = "kojo-00000000.erbm",
            functionCount = 1,
            instructionCount = 1,
            entryFunction = "B_HELLO",
            sourceFileNames = listOf(PATCH_DISK_NAME),
            parseWarnings = emptyList(),
            versionChange = ImportVersionChange.Reinstall(""),
        )
        assertEquals("重装：设置与数据保留", detail.versionChangeSummaryLine(ModImportCopy.ZH))
    }

    @Test
    fun `设置保留——重装后 settings 文件仍在且逐字节不变`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        val values = mapOf("volume" to "80", "theme" to "dark")
        assertTrue("测试前置：设置应写入成功", ModSettingsStore.write(rt2, packageId, values))
        val settings = ModSettingsStore.settingsFile(rt2, packageId)
        val before = settings.readBytes()

        val again = importPatchSource(controllerIn(tmp, contextOf()))

        assertEquals(ImportVersionChange.Reinstall("1"), again.versionChange)
        assertTrue("升级/重装不得删设置文件", settings.isFile)
        assertArrayEquals("设置内容必须逐字节不变", before, settings.readBytes())
        assertEquals(values, ModSettingsStore.read(rt2, packageId))
    }

    @Test
    fun `设置保留——版本变化重导后旧资源备份不残留为新包成员`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val v1 = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            "$packageId.assets/old.png" to byteArrayOf(1, 2, 3),
        )
        importedDetailOf(controller.import(listOf(PickedModFile("kojo_mod_v1.ZIP", v1))))
        rewriteInstalledVersion(tmp, packageId, "0.9")

        val v2 = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            "$packageId.assets/new.png" to byteArrayOf(7, 7, 7),
        )
        val detail = importedDetailOf(controller.import(listOf(PickedModFile("kojo_mod_v2.ZIP", v2))))

        assertEquals(ImportVersionChange.Changed("0.9", "1"), detail.versionChange)
        val assets = File(
            File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME),
            packageId + ModPackageInventory.ASSET_DIR_SUFFIX,
        )
        assertTrue("新版资源应在", File(assets, "new.png").isFile)
        assertFalse("旧版资源必须被整目录替换", File(assets, "old.png").exists())
        assertTrue("资源备份/临时目录不得残留：${rt2ResidueOf(tmp)}", rt2ResidueOf(tmp).isEmpty())
        // 四件套俱全即「包成员」；.bak- 残留不得混进成员名单。代码身份侧车不产生。
        for (name in importedArtifactNames(packageId)) {
            assertTrue("重导后成员应俱全：$name", File(File(tmp, "mods"), "rt2/$name").isFile)
        }
        assertFalse(
            "普通口上包重导后也不得有代码身份侧车",
            File(File(tmp, "mods"), "rt2/${packageId + ModPackageInventory.CODE_ID_EXTENSION}").exists(),
        )
    }

    // ------------------------------------------------------------------
    // 判据 7：代码产物面（ADR-013 D1）接线——zip 根 code.mod → mods/rt2/code/<pkg>/<sha16>.mod
    // ------------------------------------------------------------------

    /** 构造一份合法 `.mod` 包字节（ADR-013 D1：classes.dex + manifest.json）。 */
    private fun codeModZip(packageId: String): ByteArray =
        zipOf(
            "classes.dex" to byteArrayOf(0x64, 0x65, 0x78, 0x0a),
            "manifest.json" to
                """{"packageId":"$packageId","version":"1","apiVersion":1}""".toByteArray(Charsets.UTF_8),
        )

    /** `eratw-pack.json` 最小声明（schema + packageId + 可解析 version）。 */
    private fun packMetaJson(packageId: String): ByteArray =
        """{"schema":1,"packageId":"$packageId","version":"1.0"}""".toByteArray(Charsets.UTF_8)

    /**
     * 非代码包的真实导入产物五件（写序与导入链同源）：`.sources` / `.sources.sha256` /
     * `.manifest` / `.erbm` / `.assetmap`。代码身份侧车 `.codeid` 只属带 `code.mod` 的包，
     * 故这里显式列出，不走 [ModPackageInventory.memberNames]（「全部包成员」名单）。
     */
    private fun importedArtifactNames(packageId: String): List<String> = listOf(
        packageId + ModPackageInventory.SOURCES_EXTENSION,
        packageId + ModPackageInventory.FINGERPRINT_EXTENSION,
        packageId + ModPackageInventory.MANIFEST_EXTENSION,
        packageId + ModPackageInventory.MODULE_EXTENSION,
        packageId + ModPackageInventory.ASSETMAP_EXTENSION,
    )

    @Test
    fun `代码产物面——带合法 code 产物的 zip 导入成功后 code 目录有只读产物`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val codeBytes = codeModZip(packageId)
        val zip = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            CODE_MOD_ENTRY to codeBytes,
        )
        importedDetailOf(controller.import(listOf(PickedModFile("kojo_code.ZIP", zip))))
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        val artifacts = ModCodeStore(rt2).list(packageId)
        assertEquals("code/ 下应有 1 份产物", 1, artifacts.size)
        assertArrayEquals("产物字节 = 包内 code.mod 条目", codeBytes, artifacts.single().file.readBytes())
        assertFalse("产物必须只读", artifacts.single().file.canWrite())
        assertTrue("正常路径不得残留 tmp：${rt2ResidueOf(tmp)}", rt2ResidueOf(tmp).isEmpty())
    }

    @Test
    fun `代码产物面——声明身份与内层 manifest 不符时整包 IDENTITY 失败且不落代码产物`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 新语义（身份一致化）：`eratw-pack.json` 的 packageId 是代码包的运行期身份，声明在场
        // 时以它为准；内层 manifest 必须与它一致 —— 不一致 = IDENTITY，不再与内容派生的磁盘 id 比。
        val zip = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            PACK_META_ENTRY_NAME to packMetaJson(DECLARED_CODE_ID),
            CODE_MOD_ENTRY to codeModZip("kojo-deadbeef"),
        )
        val outcome = controller.import(listOf(PickedModFile("kojo_bad.ZIP", zip)))
        val failure = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("代码产物身份与声明不符应整包失败，实为 $outcome")
        assertEquals(ModImportFailureKind.IDENTITY, failure.kind)
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        assertFalse("失败不得落下任何代码产物文件", File(rt2, "code").walkTopDown().any { it.isFile })
        assertTrue("失败不得残留 tmp：${rt2ResidueOf(tmp)}", rt2ResidueOf(tmp).isEmpty())
    }

    @Test
    fun `代码产物面——无声明时回退内层 manifest 身份并通过`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        // 新语义：`eratw-pack.json` 未声明 packageId ⇒ 运行期身份回退内层 manifest 的 packageId，
        // 与内容派生的磁盘 id 无关 —— 故这里用与磁盘 id 不同的内层身份也应当通过并写进身份侧车。
        val innerId = "kojo-deadbeef"
        val zip = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            CODE_MOD_ENTRY to codeModZip(innerId),
        )
        importedDetailOf(controller.import(listOf(PickedModFile("kojo_fallback.ZIP", zip))))
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        assertEquals(
            "身份侧车应记回退后的内层身份（磁盘命名空间仍是 kojo-<8hex>）",
            CodeIdSidecar.Bound(innerId),
            ModCodeIdentity.read(rt2, packageId),
        )
        assertEquals("代码产物仍按磁盘命名空间落盘", 1, ModCodeStore(rt2).list(packageId).size)
        assertTrue("正常路径不得残留 tmp：${rt2ResidueOf(tmp)}", rt2ResidueOf(tmp).isEmpty())
    }

    @Test
    fun `代码产物面——普通口上包零副作用：不建 code 目录`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        importPatchSource(controller)
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        assertFalse("没有 code.mod 的普通包不得新建 code/", File(rt2, "code").exists())
    }

    @Test
    fun `代码产物面——只有 code 产物没有口上源的 zip 整包拒导（STORAGE）`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf(CODE_MOD_ENTRY to codeModZip("kojo-1a2b3c4d"))
        val outcome = controller.import(listOf(PickedModFile("kojo_asset.ZIP", zip)))
        val failure = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("无口上源却声明代码产物应整包失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failure.kind)
    }

    // ------------------------------------------------------------------
    // 判据 8：⑤‴ 角色模板落盘失败——旁挂媒体暂存面必须随失败整树回收（M1-001）
    // ------------------------------------------------------------------

    /** `eratw-pack.json` 带 `resources` 声明（媒体面随包投递）的最小元数据。 */
    private val mediaPackMetaJson =
        "{\"schema\":1,\"packageId\":\"eratw.demo\",\"version\":\"1.0\",\"resources\":\"demo\"}"

    private val mediaPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)

    @Test
    fun `角色模板落盘失败——媒体暂存目录随失败整树回收不留tmp`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val zip = zipOf(
            "KOJO_MEDIA_C.ERB" to "@B_HELLO_MC\nCALL A_ONE(3)\nRETURN 0\n".toByteArray(Charsets.UTF_8),
            PACK_META_ENTRY_NAME to mediaPackMetaJson.toByteArray(Charsets.UTF_8),
            "resources/mod/demo/a.png" to mediaPng,
            "CSV/Chara/Chara999.csv" to "番号,999,\n".toByteArray(Charsets.UTF_8),
        )
        val packageId = controller.packageIdFor(listOf("KOJO_MEDIA_C.ERB"))
        // 用一个普通文件占住 `<pkg>.chara` 落盘路径：⑤‴ 的 ensureArtifactDir 建不出目录必抛
        // IOException——可控地走进 chara 落盘失败路径，不靠磁盘故障注入。
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)
        val charaBlocker = File(rt2, packageId + ".chara")
        assertTrue(charaBlocker.parentFile!!.mkdirs() || charaBlocker.parentFile!!.isDirectory)
        charaBlocker.writeBytes(byteArrayOf(1))

        val outcome = controller.import(listOf(PickedModFile("kojo_media_c.ZIP", zip)))

        val failure = outcome as? ModImportOutcome.Failed
            ?: throw AssertionError("chara 落盘路径被文件占住应整包 STORAGE 失败，实为 $outcome")
        assertEquals(ModImportFailureKind.STORAGE, failure.kind)
        assertTrue("失败消息不得为空：${failure.message}", failure.message.isNotEmpty())
        assertEquals(
            "失败必须把旁挂媒体暂存面一起回收（mods/rt2 不得留媒体 tmp 目录）：${rt2ResidueOf(tmp)}",
            emptyList<String>(),
            rt2ResidueOf(tmp),
        )
        assertFalse("回收不等于提交：媒体文件不得就位", File(tmp, "resources/mod/demo/a.png").exists())
    }

    // ------------------------------------------------------------------
    // A1 负控：chara 落盘失败 ⇒ 四件套仍是旧版（前移后的 fail-closed 边界）
    // ------------------------------------------------------------------

    @Test
    fun `A1 负控——chara 落盘失败时四件套仍是首次导入的旧版且成功页不出现`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)

        // 首次导入（无 chara 模板）：四件套正常落盘，记下旧版四件字节。
        val first = zipOf(PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8))
        importedDetailOf(controller.import(listOf(PickedModFile("kojo_a1_first.ZIP", first))))
        val four = listOf(
            packageId + ModPackageInventory.SOURCES_EXTENSION,
            packageId + ModPackageInventory.FINGERPRINT_EXTENSION,
            packageId + ModPackageInventory.MANIFEST_EXTENSION,
            packageId + ModPackageInventory.MODULE_EXTENSION,
        )
        val oldBytes = four.map { File(rt2, it).readBytes() }
        assertTrue("前置：四件套已落盘", four.all { File(rt2, it).isFile })

        // 二次导入同包 + 带 chara 模板，但用普通文件占住 `<pkg>.chara` 落盘路径 ⇒
        // ⑤‴ chara 相位抛 IOException。A1 前移后该相位在四件套提交**之前**，故四件套必须不动。
        val second = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            "CSV/Chara/Chara999.csv" to "番号,999,\n".toByteArray(Charsets.UTF_8),
        )
        val charaBlocker = File(rt2, packageId + ".chara")
        assertTrue(charaBlocker.parentFile!!.mkdirs() || charaBlocker.parentFile!!.isDirectory)
        charaBlocker.writeBytes(byteArrayOf(1))

        val outcome = controller.import(listOf(PickedModFile("kojo_a1_second.ZIP", second)))
        assertTrue("chara 落盘失败必须整包失败，实为 $outcome", outcome is ModImportOutcome.Failed)

        // 四件套逐字节仍是旧版：失败没有把本次产物换上去。
        four.forEachIndexed { i, name ->
            assertArrayEquals("A1：四件套第 $i 件 $name 必须仍是旧版", oldBytes[i], File(rt2, name).readBytes())
        }
        // 文案不再谎称「已回滚」：chara 失败走 artifactSaveFailedFormat，本就不含回滚字样。
        val message = (outcome as ModImportOutcome.Failed).message
        assertFalse("失败文案不得声称本次导入已回滚：$message", message.contains("已回滚"))
    }

    // ------------------------------------------------------------------
    // A1 负控：四件套 commit 失败 ⇒ 代码产物面对称恢复、无坏引用（undo-log）
    // ------------------------------------------------------------------

    @Test
    fun `A1 负控——四件套提交失败时代码产物面恢复旧版且codeid与地址键自洽`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val rt2 = File(File(tmp, "mods"), ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)

        // 首次导入 v1（旧版本）：代码产物 + .codeid 落盘成功。
        val first = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            PACK_META_ENTRY_NAME to packMetaJson(V1_RUNTIME_ID),
            CODE_MOD_ENTRY to codeV1Bytes(V1_RUNTIME_ID),
        )
        importedDetailOf(controller.import(listOf(PickedModFile("kojo_face_v1.ZIP", first))))
        val oldArtifacts = ModCodeStore(rt2).list(packageId).map { it.file.readBytes() }
        val oldNames = ModCodeStore(rt2).list(packageId).map { it.file.name }
        assertEquals("前置：旧版代码产物 1 件", 1, oldArtifacts.size)
        val oldIdentity = ModCodeIdentity.read(rt2, packageId)
        assertEquals("前置：.codeid 记 v1 身份", CodeIdSidecar.Bound(V1_RUNTIME_ID), oldIdentity)

        // 二次导入 v2 + 注入四件套 commit 失败（第一次换名就抛）。commit 前 v2 代码产物已
        // finalize（写新 .codeid + prune 旧 v1），失败支必须靠 undo-log 把 v1 与旧 .codeid 写回。
        val second = zipOf(
            PATCH_DISK_NAME to patchSource.toByteArray(Charsets.UTF_8),
            PACK_META_ENTRY_NAME to packMetaJson(V2_RUNTIME_ID),
            CODE_MOD_ENTRY to codeV2Bytes(V2_RUNTIME_ID),
        )
        var moveCalls = 0
        val failingMove: (File, File) -> Unit = { _, _ ->
            moveCalls++
            throw IOException("注入：四件套提交第 $moveCalls 次换名失败")
        }
        val outcome = controller.import(listOf(PickedModFile("kojo_face_v2.ZIP", second)), fourPieceMove = failingMove)
        assertTrue("四件套提交失败必须整包失败，实为 $outcome", outcome is ModImportOutcome.Failed)
        assertTrue("注入缝必须真的触发了 commit 换名", moveCalls > 0)

        // 判据：代码产物面回到 v1（字节 + 地址键名逐字），.codeid 与地址键自洽（仍指 v1 身份）。
        val afterArtifacts = ModCodeStore(rt2).list(packageId)
        assertEquals("失败后代码产物仍是 1 件 v1（新地址键成孤儿不得留）", 1, afterArtifacts.size)
        assertEquals("失败后地址键名回到旧版", oldNames, afterArtifacts.map { it.file.name })
        assertArrayEquals("失败后代码产物字节回到旧版", oldArtifacts.single(), afterArtifacts.single().file.readBytes())
        assertEquals("失败后 .codeid 回到旧身份（无坏引用）", oldIdentity, ModCodeIdentity.read(rt2, packageId))
        // 四件套也逐字节是旧版（A1 前移 + 事务回滚）。
        val four = listOf(
            packageId + ModPackageInventory.SOURCES_EXTENSION,
            packageId + ModPackageInventory.FINGERPRINT_EXTENSION,
            packageId + ModPackageInventory.MANIFEST_EXTENSION,
            packageId + ModPackageInventory.MODULE_EXTENSION,
        )
        assertTrue("失败后四件套仍全在", four.all { File(rt2, it).isFile })
        assertFalse("成功页判据：失败 outcome 不是 Imported", outcome is ModImportOutcome.Imported)
    }

    /** 与 [codeModZip] 同形、仅 dex 字节不同的 v1/v2 代码产物，确保 sha 地址键不同。 */
    private fun codeV1Bytes(packageId: String): ByteArray = codeModZipWithDex(packageId, byteArrayOf(1, 1, 1, 1))
    private fun codeV2Bytes(packageId: String): ByteArray = codeModZipWithDex(packageId, byteArrayOf(2, 2, 2, 2))
    private fun codeModZipWithDex(packageId: String, dex: ByteArray): ByteArray = zipOf(
        "classes.dex" to dex,
        "manifest.json" to
            """{"packageId":"$packageId","version":"1","apiVersion":1}""".toByteArray(Charsets.UTF_8),
    )

    // ------------------------------------------------------------------
    // B1 取消（裁定 A）：边界停 / 过写盘边界无效 / 折成取消事件（不落失败面）
    // ------------------------------------------------------------------

    /**
     * 带取消令牌的控制器，并在**真实链自己进入 [stage] 时**请求取消。
     *
     * 用进度出口来触发，而不是睡线程或定时器：相位进入是确定性事件，用例因此没有时间窗，
     * 也不会因为机器快慢而偶发（判定发生在链内，不是测试内）。
     */
    private fun controllerThatCancelsAt(tmp: File, stage: ModImportStage): ModImportController {
        val token = ModImportCancellation()
        return ModImportController(
            modStore = ModStore(File(tmp, "mods")),
            baseSource = { contextOf() },
            gameRoot = tmp,
            onProgress = { progress -> if (progress.stage == stage) token.request() },
            cancellation = token,
        )
    }

    @Test
    fun `取消在编译相位生效——抛取消异常且 mods 下零产物`() {
        val tmp = tempDir()
        val controller = controllerThatCancelsAt(tmp, ModImportStage.COMPILE)
        try {
            controller.import(listOf(PickedModFile(PATCH_DISK_NAME, patchSource.toByteArray(Charsets.UTF_8))))
            fail("编译相位请求的取消必须在下一个相位边界抛出（判据①：取消后盘上零残留）")
        } catch (expected: ModImportCancelledException) {
            // 预期：取消是控制流，不是 ModImportOutcome.Failed（失败面归"包坏了"）
        }
        val mods = File(tmp, "mods")
        assertFalse("取消后不许留留档源", File(mods, PATCH_DISK_NAME).exists())
        assertFalse("取消后不许建 mods/rt2 产物", File(mods, "rt2").exists())
    }

    @Test
    fun `取消过晚——写盘段之后再请求无效 导入照常成功`() {
        val tmp = tempDir()
        val controller = controllerThatCancelsAt(tmp, ModImportStage.WRITE)
        val outcome = controller.import(listOf(PickedModFile(PATCH_DISK_NAME, patchSource.toByteArray(Charsets.UTF_8))))
        assertTrue(
            "过了写盘边界的取消必须无效（判据②）：盘上已是新包，报取消就是撒谎。实为 $outcome",
            outcome is ModImportOutcome.Imported,
        )
        val packageId = controller.packageIdFor(listOf(PATCH_DISK_NAME))
        val rt2 = File(File(tmp, "mods"), "rt2")
        assertTrue(
            "取消作废后产物照常落齐（.erbm + manifest）",
            File(rt2, packageId + ModPackageInventory.MODULE_EXTENSION).isFile &&
                File(rt2, packageId + ModPackageInventory.MANIFEST_EXTENSION).isFile,
        )
    }

    @Test
    fun `取消经 dispatcher 折成 ImportCancelled 事件 不产失败事件`() {
        val tmp = tempDir()
        val controller = controllerThatCancelsAt(tmp, ModImportStage.COMPILE)
        val request = ModImportRequest(
            picked = listOf(PickedModFile(PATCH_DISK_NAME, patchSource.toByteArray(Charsets.UTF_8))),
            readErrors = emptyList(),
            copy = ModImportCopy.ZH,
            modRuntimeEnabled = true,
            codeGateEnabled = true,
        )
        val event = modImportEventFor(request, controller, null)
        assertTrue(
            "取消必须折成 ImportCancelled（不产失败事件、不产结果事件）。实为 $event",
            event is ModImportEvent.ImportCancelled,
        )
    }

    @Test
    fun `批导入的封印只作用于当前一项 后续项仍可取消`() {
        val tmp = tempDir()
        val token = ModImportCancellation()
        var unpackSeen = 0
        val controller = ModImportController(
            modStore = ModStore(File(tmp, "mods")),
            baseSource = { contextOf() },
            gameRoot = tmp,
            onProgress = { progress ->
                // 第 2 项开始解包时才请求取消：此时第 1 项早已整条跑完（子令牌封印过、父令牌没有）。
                if (progress.stage == ModImportStage.UNPACK && ++unpackSeen == 2) token.request()
            },
            cancellation = token,
        )
        val outcome = controller.importBatch(
            listOf(
                PickedModFile("A.zip", zipOf("A_PATCH.ERB" to patchSource.toByteArray(Charsets.UTF_8))),
                PickedModFile("B.zip", zipOf("B_PATCH.ERB" to patchSource.toByteArray(Charsets.UTF_8))),
            ),
        )
        assertTrue("第 2 项必须被取消（第 1 项封印令牌不许连坐后续项）", outcome.cancelled)
        assertEquals("第 1 项已独立提交，不回退", 1, outcome.succeededCount)
        assertEquals("取消项不入 items（取消不是失败，也不产生事务结果）", 1, outcome.items.size)
        assertEquals("留下的那一项是第 1 个包", "A.zip", outcome.items.single().zipName)
    }

    // ------------------------------------------------------------------
    // C2 前置依赖（装入前体检）：门口拒 / 盘上零改动 / 装上前置后可导 / 声明随产物进 manifest
    // ------------------------------------------------------------------

    /** 带 `requires` 声明的口上包 zip（声明面与源同包，导入端只读 pack.json）。 */
    private fun depZip(requiresJson: String): ByteArray = zipOf(
        "A_PATCH.ERB" to patchSource.toByteArray(Charsets.UTF_8),
        "eratw-pack.json" to
            """{"schema":1,"packageId":"author.depmod","version":"1","requires":[$requiresJson]}"""
                .toByteArray(Charsets.UTF_8),
    )

    @Test
    fun `缺前置在门口拒绝——DEPENDENCY 盘上零改动 装上前置后同一包可导`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        val mods = File(tmp, "mods")
        val rt2 = File(mods, "rt2")

        // ① 缺前置：拒在编译之前 ⇒ 源留档与 rt2 产物都不许出现（fail-closed、零落盘）。
        val rejected = controller.import(listOf(PickedModFile("dep.zip", depZip("\"eratw.nope\""))))
        val failure = rejected as? ModImportOutcome.Failed
            ?: throw AssertionError("缺前置必须被拒（fail-closed），实为 $rejected")
        assertEquals(ModImportFailureKind.DEPENDENCY, failure.kind)
        assertTrue("文案要点名缺的是哪个包：${failure.message}", failure.message.contains("eratw.nope"))
        assertFalse("拒装时不许留档源", File(mods, "A_PATCH.ERB").exists())
        assertFalse("拒装时不许建 mods/rt2", rt2.exists())

        // ② 装上前置：盘上出现该 packageId 的 manifest 即算在场（在场口径 = 已装 manifest 的
        // packageId）。用一次真实导入的 descriptor 改身份写出，避免手拼 manifest 格式。
        val plain = controller.import(listOf(PickedModFile("A_PATCH.ERB", patchSource.toByteArray(Charsets.UTF_8))))
        val detail = (plain as? ModImportOutcome.Imported)?.detail
            ?: throw AssertionError("自身包应能导入，实为 $plain")
        val ownId = detail.patchFileName.removeSuffix(ModPackageInventory.MODULE_EXTENSION)
        val ownManifest = File(rt2, ownId + ModPackageInventory.MANIFEST_EXTENSION)
        val descriptor = ManifestCodec.decode(ownManifest.readBytes())
        File(rt2, "eratw.nope" + ModPackageInventory.MANIFEST_EXTENSION)
            .writeBytes(ManifestCodec.encode(descriptor.copy(packageId = "eratw.nope")))

        // ③ 同一个包再导：前置在场 ⇒ 放行，且声明随产物进 manifest（装配期同源判据的输入面）。
        val accepted = controller.import(listOf(PickedModFile("dep.zip", depZip("\"eratw.nope\""))))
        assertTrue("前置在场后同一个包必须可导，实为 $accepted", accepted is ModImportOutcome.Imported)
        val written = ManifestCodec.decode(ownManifest.readBytes())
        assertEquals("依赖声明必须原样随产物进 manifest", listOf("eratw.nope"), written.requires)
    }

    @Test
    fun `依赖声明无法解析时同样在门口拒绝——DEPENDENCY 且盘上零改动`() {
        val tmp = tempDir()
        val controller = controllerIn(tmp, contextOf())
        // 非字符串条目（`[123]`）：形状就坏了，连「猜着放行」的余地都没有 —— 读不准不能退化空依赖。
        val rejected = controller.import(listOf(PickedModFile("dep.zip", depZip("123"))))
        val failure = rejected as? ModImportOutcome.Failed
            ?: throw AssertionError("坏依赖声明必须被拒（读不准就不能猜着放行），实为 $rejected")
        assertEquals(ModImportFailureKind.DEPENDENCY, failure.kind)
        assertTrue("文案要点名是声明坏了：${failure.message}", failure.message.contains("requires"))
        assertFalse("拒装时不许建 mods/rt2", File(File(tmp, "mods"), "rt2").exists())
    }

    private companion object {
        /** 补丁唯一落盘名：同一常量 ⇒ 同一 packageId，第二次起就是「覆盖同包」。 */
        private const val PATCH_DISK_NAME = "KOJO_PATCH.ERB"

        /** A1 负控两版代码产物的运行期身份（声明在 pack.json，写进 .codeid），必须不同。 */
        private const val V1_RUNTIME_ID = "kojo-facev1"
        private const val V2_RUNTIME_ID = "kojo-facev2"

        /** 代码包运行期身份的声明值（`eratw-pack.json.packageId`）。 */
        private const val DECLARED_CODE_ID = "author.codemod"

        /** 合成 base sha（64 位小写十六进制；装载端到端用例里与补丁头逐字一致）。 */
        private val BASE_SHA = "a".repeat(64)
    }
}

/** [tempDir] 的顶层兜底（私有扩展）：JVM 测试专用。 */
private fun tempDir(): File = Files.createTempDirectory("eratw-modimport").toFile()
