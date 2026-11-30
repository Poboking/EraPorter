package com.eratw.port.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 产物落盘事务的三条硬语义：全成功原子落盘、校验失败零写入、切换中途失败整体回滚。
 *
 * 断言口径：正式名之外的残留（`.tmp` / `.bak`）必须为零 —— 回滚不等于「留下备份」，
 * 更不等于「新件 + 旧件并存」。
 */
class ModArtifactTransactionTest {

    private fun tempDir(): File = Files.createTempDirectory("rt2-tx").toFile()

    private fun plainMove(source: File, target: File) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun leftovers(dir: File): List<String> = dir.listFiles().orEmpty()
        .map { it.name }
        .filter { it.endsWith(".tmp") || it.endsWith(".bak") }

    @Test
    fun `全部成功时三件齐落 无临时与备份残留`() {
        val dir = tempDir()
        try {
            ModArtifactTransaction.commit(
                dir,
                listOf(
                    ArtifactPiece("a.erbm", "A".toByteArray()),
                    ArtifactPiece("b.manifest", "B".toByteArray()),
                    ArtifactPiece("c.sources", "C".toByteArray()),
                ),
            )
            assertArrayEquals("A".toByteArray(), File(dir, "a.erbm").readBytes())
            assertArrayEquals("B".toByteArray(), File(dir, "b.manifest").readBytes())
            assertArrayEquals("C".toByteArray(), File(dir, "c.sources").readBytes())
            assertEquals(emptyList<String>(), leftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `校验失败时旧件一个字节不动 也不留临时件`() {
        val dir = tempDir()
        try {
            File(dir, "a.erbm").writeText("OLD-A")
            File(dir, "b.manifest").writeText("OLD-B")
            val failure = runCatching {
                ModArtifactTransaction.commit(
                    dir,
                    listOf(
                        ArtifactPiece("a.erbm", "NEW-A".toByteArray()),
                        ArtifactPiece("b.manifest", "NEW-B".toByteArray()),
                    ),
                    validate = { throw IllegalStateException("坏容器") },
                )
            }.exceptionOrNull()
            assertTrue(failure is ModArtifactTransaction.ValidationFailed)
            assertEquals("OLD-A", File(dir, "a.erbm").readText())
            assertEquals("OLD-B", File(dir, "b.manifest").readText())
            assertEquals(emptyList<String>(), leftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `第三件换名失败时前两件回滚为旧内容`() {
        val dir = tempDir()
        try {
            File(dir, "a.erbm").writeText("OLD-A")
            File(dir, "b.manifest").writeText("OLD-B")
            File(dir, "c.sources").writeText("OLD-C")
            val failure = runCatching {
                ModArtifactTransaction.commit(
                    dir,
                    listOf(
                        ArtifactPiece("a.erbm", "NEW-A".toByteArray()),
                        ArtifactPiece("b.manifest", "NEW-B".toByteArray()),
                        ArtifactPiece("c.sources", "NEW-C".toByteArray()),
                    ),
                    move = { source, target ->
                        // 只在「tmp → 正式名」这一步注入失败；回滚是 bak → 正式名，必须放行。
                        if (source.name.endsWith(".tmp") && target.name == "c.sources") {
                            throw IOException("注入：第三件换名失败")
                        }
                        plainMove(source, target)
                    },
                )
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("OLD-A", File(dir, "a.erbm").readText())
            assertEquals("OLD-B", File(dir, "b.manifest").readText())
            assertEquals("OLD-C", File(dir, "c.sources").readText())
            assertEquals(emptyList<String>(), leftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `新包换名失败时不留半成品`() {
        val dir = tempDir()
        try {
            runCatching {
                ModArtifactTransaction.commit(
                    dir,
                    listOf(
                        ArtifactPiece("a.erbm", "NEW-A".toByteArray()),
                        ArtifactPiece("b.manifest", "NEW-B".toByteArray()),
                        ArtifactPiece("c.sources", "NEW-C".toByteArray()),
                    ),
                    move = { source, target ->
                        // 只在「tmp → 正式名」这一步注入失败；回滚是 bak → 正式名，必须放行。
                        if (source.name.endsWith(".tmp") && target.name == "c.sources") {
                            throw IOException("注入：第三件换名失败")
                        }
                        plainMove(source, target)
                    },
                )
            }.exceptionOrNull() ?: fail("注入失败点必须抛出")
            assertFalse(File(dir, "a.erbm").exists())
            assertFalse(File(dir, "b.manifest").exists())
            assertFalse(File(dir, "c.sources").exists())
            assertEquals(emptyList<String>(), leftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
