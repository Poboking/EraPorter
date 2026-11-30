package com.eratw.port.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 判据同源对拍：预览层与导入层在四个判据上必须逐项一致，防预览判据漂移
 * （任务书 B4「预览与导入判据同源」，基线 c6325538f / 本波基点 2ef992697）。
 *
 * 不改生产文件：预览侧私有白名单副本（ModImportPreview.kt:851-854）与 S4 侧
 * （ModImportMediaAssets.kt:458-461）分属两个模块，这里用**行为探针**逐扩展名对拍，
 * 任何一边漂移都会让本测试红（反向证明）。
 *
 * 纯 JVM：内存 zip + 临时目录，不碰 Android 类。
 */
class ModImportPreviewParityTest {

    /** 包身份：预览的源包哈希必须与导入控制器逐位相同（含顺序无关）。 */
    @Test
    fun `判据1——包身份与控制器逐位对拍且顺序无关改名即变`() {
        val tmp = Files.createTempDirectory("eratw-parity").toFile()
        val controller = ModImportController(
            modStore = com.eratw.port.platform.storage.ModStore(File(tmp, "mods")),
            baseSource = { ParityFixture.baseContext() },
            gameRoot = tmp,
        )
        val names = listOf("src/A.ERB", "src/B.erh", "C.erb")
        assertEquals("预览判据必须与控制器同位", controller.packageIdFor(names), ModImportPreview.sourcePackageId(names))
        assertEquals("输入顺序不改身份", controller.packageIdFor(names.reversed()), ModImportPreview.sourcePackageId(names))
        val renamed = controller.packageIdFor(listOf("src/A.ERB", "src/B.erh", "D.erb"))
        assertFalse(
            "改一个文件名必须换身份（反向证明：不是常量）",
            renamed == ModImportPreview.sourcePackageId(names),
        )
    }

    /**
     * 判据2——媒体扩展名白名单：对每个候选扩展名造一个条目，预览是否把它计入 extensions
     * 必须与 S4 是否采信（Plan.entryCount）逐一相等。任一边漂移即红（反向证明）。
     */
    @Test
    fun `判据2——媒体扩展名白名单预览与S4逐项对拍`() {
        val candidates = listOf("png", "jpg", "jpeg", "webp", "txt", "csv", "mp3", "ogg", "wav", "bin", "PDF")
        for (ext in candidates) {
            val tmp = Files.createTempDirectory("eratw-parity").toFile()
            val zip = ParityFixture.zipOf(
                "eratw-pack.json" to ParityFixture.packMeta("demo"),
                "resources/mod/demo/a.$ext" to ByteArray(8) { 1 },
            )
            val picked = listOf(PickedModFile("媒体.zip", zip))
            val rt2 = File(tmp, "mods/rt2")
            val probeId = "kojo-parity"

            val previewCount = ModImportPreview.compute(picked, rt2).let { preview ->
                val ready = preview as? Preview.Ready ?: throw AssertionError("预览不可用：$preview")
                ready.media?.extensions?.sumOf { it.count } ?: 0
            }
            val staged = ModImportMediaAssets.stageSafely(
                archiveZips = listOf(zip),
                target = ModImportMediaAssets.MediaTarget(probeId, "demo", tmp, rt2),
                copy = ModImportCopy.ZH,
            )
            val importCount = staged.entryCount
            assertEquals(
                "扩展名 $ext 采信面不一致：预览=$previewCount 导入=$importCount",
                importCount > 0,
                previewCount > 0,
            )
            tmp.deleteRecursively()
        }
    }

    /** 判据3——媒体目录冲突：预览点名的占用包与 S4 拒绝时点名的占用包必须一致。 */
    @Test
    fun `判据3——媒体目录冲突判据与S4对拍`() {
        val tmp = Files.createTempDirectory("eratw-parity").toFile()
        val rt2 = File(tmp, "mods/rt2")
        rt2.mkdirs()
        val manifest = ModImportMediaAssets.MANIFEST_VERSION + " " +
            ModImportMediaAssets.MANIFEST_DIR_KEY + "demo\n"
        File(rt2, "kojo-owner-b4" + ModImportMediaAssets.MEDIA_MANIFEST_SUFFIX).writeText(manifest)

        val zip = ParityFixture.zipOf(
            "eratw-pack.json" to ParityFixture.packMeta("demo"),
            "resources/mod/demo/a.png" to ByteArray(8) { 1 },
        )
        val picked = listOf(PickedModFile("媒体.zip", zip))
        val ready = ModImportPreview.compute(picked, rt2) as? Preview.Ready
            ?: throw AssertionError("预览不可用")
        val previewOwner = ready.warnings.filterIsInstance<PreviewWarning.MediaDirConflict>()
            .single().ownerPackageId

        // S4 的目录冲突是 MediaDirConflictException（非 IOException，stageSafely 只吞 IO），
        // 直接抛出即证明拒绝；其消息与预览点名的占用包必须一致。
        val rejection = runCatching {
            ModImportMediaAssets.stageSafely(
                archiveZips = listOf(zip),
                target = ModImportMediaAssets.MediaTarget("kojo-new-b4", "demo", tmp, rt2),
                copy = ModImportCopy.ZH,
            )
        }.exceptionOrNull()
        assertTrue("S4 必须因目录冲突拒绝", rejection is ModImportMediaAssets.MediaDirConflictException)
        assertTrue(
            "S4 拒绝理由要点名同一个占用包：${rejection?.message}",
            rejection?.message?.contains(previewOwner) == true,
        )
        assertEquals("kojo-owner-b4", previewOwner)
        tmp.deleteRecursively()
    }
}

/** 对拍夹具（内存 zip + 控制器实例，不碰 Android 类）。 */
private object ParityFixture {
    /** 自述元数据（与 ModImportPreviewTest.PreviewFixture.packMeta 同形，可信载体）。 */
    fun packMeta(name: String): ByteArray {
        val prefix = "{\"schema\":1,\"packageId\":\""
        val suffix = "\",\"version\":\"1.0\",\"resources\":\"" + name + "\"}"
        return (prefix + name + suffix).toByteArray()
    }

    fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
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

    fun baseContext(): BaseCompileContext = BaseCompileContext(
        com.eratw.port.core.loader.BootMetadata(functions = emptyList(), methodTypes = emptyMap()),
        com.eratw.port.core.compile.PatchCompiler.BaseCounts(
            instructionCount = 0,
            functionCount = 0,
            statementCount = 0,
            stringCount = 0,
            longCount = 0,
            exprCount = 0,
        ),
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        csvDir = null,
    )
}
