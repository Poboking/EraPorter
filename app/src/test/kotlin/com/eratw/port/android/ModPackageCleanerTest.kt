package com.eratw.port.android

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 包成员清扫器的两条硬语义：14 类成员（含媒体面钩子与运行期信任标记）一次清净；
 * 单件删不掉只点名、不阻断后续件。
 */
class ModPackageCleanerTest {

    private class Layout(val gameRoot: File, val rt2: File)

    private fun layout(): Layout {
        val gameRoot = Files.createTempDirectory("clean-game").toFile()
        val mods = File(gameRoot, "mods").apply { mkdirs() }
        val rt2 = File(mods, "rt2").apply { mkdirs() }
        return Layout(gameRoot, rt2)
    }

    /** 按唯一清扫表建出全部成员（钩子型与运行期标记另行布置）。 */
    private fun writeAllMembers(rt2: File, packageId: String): List<String> {
        val names = ArrayList<String>()
        for (spec in ModPackageCleaner.MEMBER_TABLE) {
            val skip = spec.shape == PackageMemberShape.HOOK ||
                spec.member == PackageMember.RUNTIME_TRUSTED
            if (skip) continue
            val name = spec.nameOf(packageId)
            names.add(name)
            val target = File(rt2, name)
            if (spec.shape == PackageMemberShape.TREE) {
                target.mkdirs()
                File(target, "child.txt").writeText("x")
            } else {
                target.writeText("x")
            }
        }
        return names
    }

    private fun writeMediaLedger(gameRoot: File, rt2: File, packageId: String): String {
        val name = packageId + ModMediaReclaim.MANIFEST_SUFFIX
        val relative = ModImportMediaAssets.RESOURCE_ROOT + packageId + "/a.png"
        val payload = File(gameRoot, relative)
        payload.parentFile.mkdirs()
        payload.writeText("png")
        File(rt2, name).writeText(
            ModImportMediaAssets.MANIFEST_VERSION + " " + ModImportMediaAssets.MANIFEST_DIR_KEY +
                packageId + "\n" + relative + "\n",
        )
        return name
    }

    @Test
    fun `14 类成员一次清净 含媒体钩子与运行期信任标记`() {
        val l = layout()
        try {
            val packageId = "kojo-clean0001"
            val runtimeId = "kojo-rt0001"
            val expected = writeAllMembers(l.rt2, packageId).toMutableList()
            expected.add(writeMediaLedger(l.gameRoot, l.rt2, packageId))
            expected.add(runtimeId + ModDexGate.TRUST_MARKER_SUFFIX)
            File(l.rt2, runtimeId + ModDexGate.TRUST_MARKER_SUFFIX).writeText("")

            val report = ModPackageCleaner.clean(
                l.rt2,
                CleanRequest(
                    packageId = packageId,
                    members = ModPackageCleaner.UNINSTALL,
                    reason = "单测：显式卸载",
                    runtimeTrustIds = listOf(runtimeId),
                    runHooks = true,
                ),
            )
            assertEquals(emptyList<String>(), report.failed)
            assertEquals(emptyList<String>(), report.hooksFailed)
            assertTrue(report.clean)
            for (name in expected) {
                assertTrue("应删除：" + name, name in report.removed)
                assertFalse("盘上不应残留：" + name, File(l.rt2, name).exists())
            }
        } finally {
            l.gameRoot.deleteRecursively()
        }
    }

    @Test
    fun `单件删不掉只点名 不阻断后续件`() {
        val l = layout()
        try {
            val packageId = "kojo-clean0002"
            val names = writeAllMembers(l.rt2, packageId)
            // `.settings` 做成非空目录：FILE 形状的 delete() 必失败（跨平台稳定注入点）。
            val settingsName = ModSettingsStore.memberName(packageId)
            File(l.rt2, settingsName).deleteRecursively()
            val settings = File(l.rt2, settingsName).apply { mkdirs() }
            File(settings, "inner.txt").writeText("x")

            val report = ModPackageCleaner.clean(
                l.rt2,
                CleanRequest(packageId, ModPackageCleaner.UNINSTALL, "单测：单件失败"),
            )
            assertEquals(listOf(settingsName), report.failed)
            assertFalse(report.clean)
            // 表里排在 `.settings` 之后的成员仍被扫到（证明不是首败即停）。
            val assetsName = packageId + ModPackageInventory.ASSET_DIR_SUFFIX
            assertTrue(assetsName in report.removed)
            assertFalse(File(l.rt2, assetsName).exists())
            val touched = names.filter { it != settingsName }
            for (name in touched) {
                assertTrue("应删除：" + name, name in report.removed)
            }
            assertTrue(settings.isDirectory)
        } finally {
            l.gameRoot.deleteRecursively()
        }
    }
}
