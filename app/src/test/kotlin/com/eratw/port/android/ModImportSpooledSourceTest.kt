package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.proc.FuncMeta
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
 * D3 的峰值判据 + 行为零变化判据（`PickedModFile` 的落盘形态）：
 *
 * 1. **常驻字节**：10 个 4 MiB 的选中包，内存形态常驻 40 MiB；落盘形态常驻 **0**
 *    （`residentBytes` 逐项量，不估）；同时 [PickedModFile.byteCount] 仍是真实包体，
 *    所以「省的是常驻，不是内容」。
 * 2. **堆读数**（改前 / 改后两组实测值）：强制 GC 后量 `total-free` 的增量——内存形态
 *    ≈ +40 MiB，落盘形态 ≈ 0。断言留足余量（GC 噪声），只用来把「降了」变成数字。
 * 3. **行为零变化**：同一份 zip 用落盘源与内存源各导一次，`mods/` 产物逐字节相同。
 *
 * 反向证明锚：把 [PickedModFile.bytes] 改回 `val bytes: ByteArray`（落盘形态在构造时整份
 * 读进字段），第 1 条的 `residentBytes == 0` 立刻红。
 */
class ModImportSpooledSourceTest {

    private fun tempDir(): File = Files.createTempDirectory("eratw-d3-peak").toFile()

    private fun metadata(): BootMetadata {
        val names = listOf("A_ONE", "A_TWO", "A_SUM", "A_DEF")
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

    private fun contextOf(): BaseCompileContext = BaseCompileContext(
        metadata(),
        PatchCompiler.BaseCounts(4000, 4, 100, 10, 5, 20),
        "d3-base-sha",
        csvDir = null,
    )

    private fun zipOf(diskName: String, label: String): ByteArray {
        val source = "@B_$label\nCALL A_ONE(3)\nPRINTL $label\nRETURN 0\n"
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
        File(artifact, "program.erbc").writeBytes(ByteArray(64))
        File(artifact, "program.meta").writeBytes(ByteArray(32))
        return root
    }

    private fun usedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        repeat(3) { System.gc() }
        Thread.sleep(50)
        return rt.totalMemory() - rt.freeMemory()
    }

    /** 往文件里写 [size] 字节（分块写，测试自己不额外占住一整份大数组）。 */
    private fun writeSized(file: File, size: Int) {
        val chunk = ByteArray(64 * 1024) { (it % 97).toByte() }
        file.outputStream().use { out ->
            var left = size
            while (left > 0) {
                val n = minOf(left, chunk.size)
                out.write(chunk, 0, n)
                left -= n
            }
        }
    }

    @Test
    fun `十包常驻字节改前四十一兆改后零`() {
        val size = 4 * 1024 * 1024
        val count = 10
        // 改前：内存形态（选中即整份进堆，旧行为）。
        val inMemory = (1..count).map { PickedModFile("p$it.ZIP", ByteArray(size)) }
        assertEquals("改前常驻 = Σ 包体", (size.toLong() * count), inMemory.sumOf { it.residentBytes.toLong() })

        // 改后：落盘形态（只留句柄）。
        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        val spooled = (1..count).map { i ->
            val target = File(dir, "src-$i.bin")
            writeSized(target, size)
            PickedModFile("p$i.ZIP", target)
        }
        assertEquals("改后常驻必须是 0", 0L, spooled.sumOf { it.residentBytes.toLong() })
        assertEquals("内容字节仍在（省的是常驻，不是内容）", size.toLong() * count, spooled.sumOf { it.byteCount })
        assertTrue("落盘源的文件必须真实存在", spooled.all { it.spoolFile?.isFile == true })
    }

    @Test
    fun `堆读数前后两组`() {
        val size = 4 * 1024 * 1024
        val count = 10

        val beforeInMemory = usedHeapBytes()
        val inMemory = (1..count).map { PickedModFile("p$it.ZIP", ByteArray(size)) }
        val afterInMemory = usedHeapBytes()
        val inMemoryDelta = afterInMemory - beforeInMemory
        // 防止被优化掉：触碰一下列表，让引用确实活着。
        assertEquals(count, inMemory.size)

        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        val beforeSpooled = usedHeapBytes()
        val spooled = (1..count).map { i ->
            val target = File(dir, "s-$i.bin")
            writeSized(target, size)
            PickedModFile("p$i.ZIP", target)
        }
        val afterSpooled = usedHeapBytes()
        val spooledDelta = afterSpooled - beforeSpooled
        assertEquals(count, spooled.size)

        println(
            "[D3 堆读数] 改前(内存形态 10×4MiB) 增量=${inMemoryDelta / 1048576} MiB；" +
                "改后(落盘形态 同 10 份) 增量=${spooledDelta / 1048576} MiB",
        )
        assertTrue("改前必须看到约 Σ 包体的增量（实测 ${inMemoryDelta / 1048576} MiB）", inMemoryDelta > 20L * 1048576)
        assertTrue("改后不许再出现同量级增量（实测 ${spooledDelta / 1048576} MiB）", spooledDelta < 20L * 1048576)
    }

    @Test
    fun `落盘源与内存源导入产物逐字节相同`() {
        val zip = zipOf("P1.ERB", "ONE")

        val memoryRoot = gameRootWithArtifact()
        val memoryOutcome = ModImportController(
            modStore = ModStore(File(memoryRoot, "mods")),
            baseSource = { contextOf() },
            gameRoot = memoryRoot,
        ).import(listOf(PickedModFile("p1.ZIP", zip)))
        assertTrue("内存源导入应成功：$memoryOutcome", memoryOutcome is ModImportOutcome.Imported)

        val cache = tempDir()
        val dir = ModImportSpool.newSelection(cache)
        val spooledFile = File(dir, "src-0.bin")
        spooledFile.writeBytes(zip)
        val spooledRoot = gameRootWithArtifact()
        val spooledOutcome = ModImportController(
            modStore = ModStore(File(spooledRoot, "mods")),
            baseSource = { contextOf() },
            gameRoot = spooledRoot,
        ).import(listOf(PickedModFile("p1.ZIP", spooledFile)))
        assertTrue("落盘源导入应成功：$spooledOutcome", spooledOutcome is ModImportOutcome.Imported)

        val memoryDigests = digestsOf(memoryRoot)
        val spooledDigests = digestsOf(spooledRoot)
        assertEquals("产物文件名集合必须一致", memoryDigests.keys, spooledDigests.keys)
        for ((path, digest) in memoryDigests) {
            assertEquals("落盘源与内存源产物必须逐字节相同：$path", digest, spooledDigests[path])
        }
    }

    private fun digestsOf(root: File): Map<String, String> {
        val mods = File(root, "mods")
        val out = sortedMapOf<String, String>()
        if (!mods.isDirectory) return out
        mods.walkTopDown().filter { it.isFile }.forEach { file ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            out[file.relativeTo(mods).path.replace('\\', '/')] =
                digest.joinToString("") { "%02x".format(it) }
        }
        return out
    }
}
