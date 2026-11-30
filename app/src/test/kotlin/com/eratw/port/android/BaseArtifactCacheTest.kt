package com.eratw.port.android

import com.eratw.port.core.code.Program
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.loader.ProgramLoader
import java.io.File
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * base 产物借用缓存的**失效闸**：命中只认「同一份字节」。
 *
 * 这条缓存把会话装载期算出来的 `Program` / `BootMetadata` 借给导入链（省掉 mmap 1.5s +
 * 侧车解析 2.6s，本机实测）。它唯一可能造成的伤害是「换了包却拿旧产物编译」——那会产出
 * 一个引用不存在函数/变量的补丁，装载期炸成砖。所以判据必须是**文件身份**（大小 + mtime），
 * 这里逐条钉住：换大小 / 换 mtime / 未装载，一律不命中。
 *
 * 第二组钉**生命周期**（2026-11-28 玩家「加口上后启动失败：上一局的内存还没释放」）：
 * 条目随发布它的宿主终结，出槽只认发布者身份；宿主 close 接线由源码钉把守。
 *
 * ## 环境门
 * `ERATW_ERBC_DIR` 指向 fresh `program.erbc` + `program.meta`：需要**真对象**（两个类都是
 * final，没有 mock 库可用，也不该为一条缓存判据去伪造 Program）。戳记用的文件是临时小文件
 * ——缓存判据不读内容，只比大小/mtime，所以不必复制 364 MiB。
 */
class BaseArtifactCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = BaseArtifactCache.clear()

    @After
    fun tearDown() = BaseArtifactCache.clear()

    /** 与生产同形的真对象装载（环境门内用）。 */
    private fun loadRealArtifacts(): Triple<Program, BootMetadata, File> {
        val erbcDir = System.getenv("ERATW_ERBC_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        assumeTrue(
            "需要 ERATW_ERBC_DIR（真产物）",
            erbcDir != null &&
                File(erbcDir, "program.erbc").isFile &&
                File(erbcDir, "program.meta").isFile,
        )
        val program = ProgramLoader.loadMapped(File(erbcDir, "program.erbc").toPath())
        val metadata = BootMetadata.read(File(erbcDir, "program.meta").toPath())
        return Triple(program, metadata, erbcDir!!)
    }

    /** 戳记文件：只提供「大小 + mtime」，内容无关。 */
    private fun stampFiles(): Pair<File, File> =
        tmp.newFile("program.erbc").apply { writeBytes(ByteArray(8)) } to
            tmp.newFile("program.meta").apply { writeText("m") }

    @Test
    fun `同产物命中_换戳记即失效`() {
        val (program, metadata, _) = loadRealArtifacts()
        val (programFile, metaFile) = stampFiles()
        val owner = Any()

        assertNull("没装载过就不许命中", BaseArtifactCache.borrow(programFile, metaFile))

        BaseArtifactCache.publish(owner, programFile, metaFile, program, metadata)
        val hit = BaseArtifactCache.borrow(programFile, metaFile)
        assertSame("命中的必须是同一个 Program 实例（借用的意义就在这里）", program, hit?.first)
        assertSame("命中的必须是同一个 BootMetadata 实例", metadata, hit?.second)

        // 同长度换内容 + 显式推 mtime：模拟「同尺寸换包」（只看大小的实现会漏掉这一例）。
        metaFile.writeText("n")
        check(metaFile.setLastModified(metaFile.lastModified() + 5_000L)) { "推不动 mtime，测试环境异常" }
        assertNull("侧车 mtime 变了就不许再借（否则拿旧产物编新补丁）", BaseArtifactCache.borrow(programFile, metaFile))

        BaseArtifactCache.publish(owner, programFile, metaFile, program, metadata)
        programFile.writeBytes(ByteArray(32))
        assertNull("产物大小变了就不许再借", BaseArtifactCache.borrow(programFile, metaFile))

        BaseArtifactCache.publish(owner, programFile, metaFile, program, metadata)
        BaseArtifactCache.clear()
        assertNull("显式清空后不许命中", BaseArtifactCache.borrow(programFile, metaFile))
    }

    @Test
    fun `出槽只认发布宿主_他主出槽不误伤`() {
        val (program, metadata, _) = loadRealArtifacts()
        val (programFile, metaFile) = stampFiles()
        val hostA = Any()
        val hostB = Any()

        BaseArtifactCache.publish(hostA, programFile, metaFile, program, metadata)
        BaseArtifactCache.discard(hostB)
        assertSame(
            "旧宿主迟到的出槽不许撅掉发布者的条目（认主语义，SessionVault.discard 同款）",
            program,
            BaseArtifactCache.borrow(programFile, metaFile)?.first,
        )

        BaseArtifactCache.discard(hostA)
        assertNull("发布宿主出槽后不许再借（否则上一局的堆被钉死，基线闸恒红）", BaseArtifactCache.borrow(programFile, metaFile))

        // 出槽之后再发布一次：新宿主自己的条目照常命中（出槽只影响那一次）。
        BaseArtifactCache.publish(hostB, programFile, metaFile, program, metadata)
        assertSame("新宿主发布后照常借用", program, BaseArtifactCache.borrow(programFile, metaFile)?.first)
    }

    /**
     * 宿主接线源码钉：close 必须出槽、publish 点必须认主且与 closed 判定互斥。
     * 两个类都挂在 Android 运行时上，JVM 单测实例化不了 GameHost，照
     * ModRuntimeSwitchWiringTest 的源码钉先例只锁接线形状；拔掉任一行本用例即红。
     */
    @Test
    fun `宿主接线_close出槽_publish认主且受closed闸`() {
        val source = File("src/main/kotlin/com/eratw/port/android/GameHost.kt").takeIf { it.isFile }
            ?: File("../app/src/main/kotlin/com/eratw/port/android/GameHost.kt")
        val host = source.readText(Charsets.UTF_8).replace("\r\n", "\n")
        assertTrue(
            "close 必须在宿主生命终点把借用缓存出槽（不然上一局的 Program 钉死进程堆，基线闸恒红）",
            host.contains("SessionVault.discard(this)") && host.contains("BaseArtifactCache.discard(this)"),
        )
        assertTrue(
            "close 的出槽必须排在 join 装载线程之后（收掉迟到的 publish）",
            host.indexOf("awaitVmExitForClose(thread") < host.indexOf("BaseArtifactCache.discard(this)"),
        )
        assertTrue(
            "装载线程的 publish 点必须走 closed 闸进认主接口（与 close 的置位互斥）",
            host.contains("publishBaseArtifactCache(programFile, metaFile, program, metadata)") &&
                host.contains("if (!closed) BaseArtifactCache.publish(this, programFile, metaFile, program, metadata)"),
        )
    }
}
