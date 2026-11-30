package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.BootMetadata
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * D2 的共享编译上下文判据（`ModBatchCompileCache`）：
 *
 * 1. **同一份现盘戳只读一次、只派生一次**——这是「N 项共用一份」的**唯一**依据（不靠墙钟）；
 * 2. **产物戳变了必须重读并重派生**——玩家换包 / 覆盖安装后不许拿旧 base 糊弄新导入；
 * 3. **数据面戳变了也要重派生**——符号表与换名字典吃 CSV，只钉产物戳会漏；
 * 4. 戳是纯读、可重入，读不到产物的空目录退化成稳定标记（两次读数相同 ⇒ 不会误命中）。
 *
 * 反向证明锚：把 [ModBatchCompileCache.baseOf] 的 `now == stamp` 命中支摘掉（永远现读），
 * 第 1 条立刻红；把 `derivedOf` 的戳比较摘掉（永远复用），第 2、3 条立刻红。
 */
class ModBatchCompileCacheTest {

    private fun tempDir(): File = Files.createTempDirectory("eratw-d2-cache").toFile()

    /** 造一份「像样」的游戏根：产物两个文件 + CSV/ERB 两目录（戳要读的都在）。 */
    private fun gameRootOf(): File {
        val root = tempDir()
        val artifact = File(root, "erbc.v1")
        artifact.mkdirs()
        File(artifact, "program.erbc").writeBytes(ByteArray(64))
        File(artifact, "program.meta").writeBytes(ByteArray(32))
        File(root, "CSV").mkdirs()
        File(root, "ERB").mkdirs()
        File(File(root, "CSV"), "Variable.csv").writeText("m;Variable;0;0;0\n")
        return root
    }

    private fun metadata(): BootMetadata = BootMetadata(functions = emptyList(), methodTypes = emptyMap())

    private fun contextOf(sha: String = "base-sha"): BaseCompileContext = BaseCompileContext(
        metadata(),
        PatchCompiler.BaseCounts(0, 0, 0, 0, 0, 0),
        sha,
        csvDir = null,
    )

    private fun derivedOf(tag: String): ModBatchCompileCache.Derived = ModBatchCompileCache.Derived(
        effective = com.eratw.port.core.config.EffectiveConfig.of(com.eratw.port.core.config.ConfigStore()),
        symbol = SymbolTableBuild(com.eratw.port.core.stmt.SymbolTable(), emptyList()),
        rename = mapOf(tag to tag),
        renameWarning = null,
    )

    @Test
    fun `同一份现盘戳只读一次 base 只派生一次`() {
        val root = gameRootOf()
        val cache = ModBatchCompileCache()
        var reads = 0
        val first = cache.baseOf(root) { reads++; contextOf() }
        val second = cache.baseOf(root) { reads++; contextOf() }
        assertSame("同戳必须复用同一份 base", first, second)
        assertEquals("同戳只许真读一次", 1, cache.baseReads)

        val d1 = cache.derivedOf(root) { derivedOf("a") }
        val d2 = cache.derivedOf(root) { derivedOf("b") }
        assertSame("同戳必须复用同一份派生读数", d1, d2)
        assertEquals("同戳只许派生一次", 1, cache.derives)
    }

    @Test
    fun `产物戳变了必须重读并重派生`() {
        val root = gameRootOf()
        val cache = ModBatchCompileCache()
        val first = cache.baseOf(root) { contextOf("v1") }
        cache.derivedOf(root) { derivedOf("v1") }

        // 换包：program.erbc 内容变长（大小 + mtime 最少一项会变，戳必失配）。
        File(File(root, "erbc.v1"), "program.erbc").writeBytes(ByteArray(128))

        val second = cache.baseOf(root) { contextOf("v2") }
        assertNotSame("产物戳变了不许再复用旧 base", first, second)
        assertEquals("换包后必须真读第二次", 2, cache.baseReads)
        val d2 = cache.derivedOf(root) { derivedOf("v2") }
        assertEquals("换包后必须重派生", 2, cache.derives)
        assertEquals("派生读数必须来自新的一轮", "v2" to "v2", (d2.rename ?: emptyMap()).entries.first().toPair())
    }

    @Test
    fun `数据面戳变了也重派生`() {
        val root = gameRootOf()
        val cache = ModBatchCompileCache()
        cache.baseOf(root) { contextOf() }
        val before = cache.derivedOf(root) { derivedOf("before") }

        // 数据面变化：CSV 目录里多一份表（不碰产物戳）。
        File(File(root, "CSV"), "Chara.csv").writeText("m;Chara;0;0;0\n")

        val after = cache.derivedOf(root) { derivedOf("after") }
        assertNotSame("CSV 变了不许再复用旧符号表", before, after)
        assertEquals("数据面戳变了必须重派生", 2, cache.derives)
        assertEquals("base 读数不受数据面影响（产物没变）", 1, cache.baseReads)
    }

    @Test
    fun `空目录的戳稳定不会误命中`() {
        val empty = tempDir()
        val a = ModBatchCompileCache.stampOf(empty)
        val b = ModBatchCompileCache.stampOf(empty)
        assertEquals("同一份空目录两次读数必须一致（纯读）", a, b)
        val cache = ModBatchCompileCache()
        cache.baseOf(empty) { contextOf() }
        assertEquals(1, cache.baseReads)
    }
}
