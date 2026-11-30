package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.platform.storage.ModStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2 批导入共享编译上下文的**端到端判据**（任务书 Wave D「3 包批导入整链 ≤ 单包 + 2×编译」）：
 *
 * 1. **共享真的发生了**：3 包一批，`baseSource.read` 只被调 1 次（D2 之前是 3 次）、派生读数
 *    也只算 1 次——用计数判据，不用墙钟（墙钟在 CI 上不稳，计数是确定的语义事实）。
 * 2. **语义等价（硬判据）**：批内 3 包的产物与「逐个单独导入」的产物**逐字节相同**
 *    （`mods/rt2/` 下每个文件的 SHA-256 逐项相等）。省时间不许省正确性。
 * 3. **单包路径不受影响**：不带共享上下文的控制器导入一次，base 只读 1 次、产物与批内同包一致。
 *
 * 反向证明锚：把 `compilePatch` 里的 `sharedCompile?.derivedOf(...)` 换成直接
 * `buildCompileInputs(...)`（不共享），第 1 条立刻红（派生 3 次）；把 `compileToModule` 的
 * `sharedCompile?.baseOf(...)` 摘掉，同样第 1 条红（base 读 3 次）。
 */
class ModImportBatchD2Test {

    private fun tempDir(): File = Files.createTempDirectory("eratw-d2-batch").toFile()

    private fun metadata(): BootMetadata {
        val names = listOf("A_ONE", "A_TWO", "A_SUM", "A_DEF")
        return BootMetadata(
            functions = names.mapIndexed { i, name ->
                com.eratw.port.core.proc.FuncMeta(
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

    private fun contextOf(sha: String = "d2-base-sha"): BaseCompileContext = BaseCompileContext(
        metadata(),
        PatchCompiler.BaseCounts(4000, 4, 100, 10, 5, 20),
        sha,
        csvDir = null,
    )

    /** 每个包一份不同的源（不同落盘名 ⇒ 不同 packageId），内容都只引用 mini base 的函数表。 */
    private fun zipOf(diskName: String, label: String): ByteArray {
        val source = """
            @B_$label
            CALL A_ONE(3)
            PRINTL $label
            RETURN 0
        """.trimIndent() + "\n"
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry(diskName))
            z.write(source.toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        return out.toByteArray()
    }

    private fun gameRootWithArtifact(): File {
        val root = tempDir()
        val artifact = File(root, "erbc.v1")
        artifact.mkdirs()
        // 只为了让「现盘戳」有东西可读（base 上下文由注入的 lambda 给，不读这两个文件）：
        File(artifact, "program.erbc").writeBytes(ByteArray(64))
        File(artifact, "program.meta").writeBytes(ByteArray(32))
        return root
    }

    /** `mods/` 下全部产物的相对路径 → SHA-256（逐字节相等的比较口径）。 */
    private fun artifactDigests(root: File): Map<String, String> {
        val mods = File(root, "mods")
        val out = sortedMapOf<String, String>()
        if (!mods.isDirectory) return out
        mods.walkTopDown().filter { it.isFile }.forEach { file ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            out[file.relativeTo(mods).path.replace('\\', '/')] = digest.joinToString("") { b ->
                "%02x".format(b)
            }
        }
        return out
    }

    @Test
    fun `三包批导入只读一次 base 只派生一次`() {
        val root = gameRootWithArtifact()
        val cache = ModBatchCompileCache()
        var baseReads = 0
        val controller = ModImportController(
            modStore = ModStore(File(root, "mods")),
            baseSource = { baseReads++; contextOf() },
            gameRoot = root,
            sharedCompile = cache,
        )
        val outcome = controller.importBatch(
            listOf(
                PickedModFile("p1.ZIP", zipOf("P1.ERB", "ONE")),
                PickedModFile("p2.ZIP", zipOf("P2.ERB", "TWO")),
                PickedModFile("p3.ZIP", zipOf("P3.ERB", "THREE")),
            ),
        )
        assertEquals("三项都要装成功", 3, outcome.items.count { it.outcome is ModImportOutcome.Imported })
        assertEquals("3 包一批只许真读 1 次 base（D2 之前是 3 次）", 1, baseReads)
        assertEquals("符号表/配置/换名字典只许派生 1 次", 1, cache.derives)
        assertEquals("缓存自报的 base 读取次数也要是 1", 1, cache.baseReads)
    }

    @Test
    fun `批内产物与逐个单包导入逐字节相同`() {
        val batchRoot = gameRootWithArtifact()
        val batchController = ModImportController(
            modStore = ModStore(File(batchRoot, "mods")),
            baseSource = { contextOf() },
            gameRoot = batchRoot,
            sharedCompile = ModBatchCompileCache(),
        )
        val zips = listOf(
            "P1.ZIP" to zipOf("P1.ERB", "ONE"),
            "P2.ZIP" to zipOf("P2.ERB", "TWO"),
            "P3.ZIP" to zipOf("P3.ERB", "THREE"),
        )
        val batchOutcome = batchController.importBatch(zips.map { PickedModFile(it.first, it.second) })
        assertEquals(3, batchOutcome.items.count { it.outcome is ModImportOutcome.Imported })

        // 参照系：同一批包逐个单独导入（每次现读 base、现派生），落另一个游戏根。
        val singleRoot = gameRootWithArtifact()
        val singleController = ModImportController(
            modStore = ModStore(File(singleRoot, "mods")),
            baseSource = { contextOf() },
            gameRoot = singleRoot,
        )
        for ((name, bytes) in zips) {
            val one = singleController.import(listOf(PickedModFile(name, bytes)))
            assertTrue("单包参照导入应成功：$name ⇒ $one", one is ModImportOutcome.Imported)
        }

        val batchDigests = artifactDigests(batchRoot)
        val singleDigests = artifactDigests(singleRoot)
        assertEquals("产物文件名集合必须一致", singleDigests.keys, batchDigests.keys)
        for ((path, digest) in singleDigests) {
            assertEquals("产物必须逐字节相同：$path", digest, batchDigests[path])
        }
        assertTrue("至少要比较到产物文件（不是空集）", batchDigests.keys.any { it.endsWith(".erbm") })
        assertTrue("manifest 也要在比较面里", batchDigests.keys.any { it.endsWith(".manifest") })
    }

    @Test
    fun `单包导入不吃共享上下文`() {
        val root = gameRootWithArtifact()
        var baseReads = 0
        val controller = ModImportController(
            modStore = ModStore(File(root, "mods")),
            baseSource = { baseReads++; contextOf() },
            gameRoot = root,
        )
        val outcome = controller.import(listOf(PickedModFile("P1.ZIP", zipOf("P1.ERB", "ONE"))))
        assertTrue(outcome is ModImportOutcome.Imported)
        assertEquals("单包导入照旧现读一次", 1, baseReads)
    }
}
