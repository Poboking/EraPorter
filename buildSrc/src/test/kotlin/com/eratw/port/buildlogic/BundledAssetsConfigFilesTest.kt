package com.eratw.port.buildlogic

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 随包配置件契约（2026-12-10「setting.json 随包」）：`stagedConfigFiles` 必须含
 * `setting.json`，且**缺文件时整条链都不动作**（staging 侧 `File.isFile` 判据 +
 * `bundledSuffixes` 不因它改压缩表）。
 *
 * 钉的三件事：
 * 1. 名单里有 `setting.json` —— eraFL 发行包自带的那份（`UseScopedVariableInstruction:true`）
 *    是**运行期真读的**（core-vm `JsonSetting.loadGameDir`），不随包就只能靠语料自适应猜；
 * 2. 名单顺序以 `emuera.config` 打头（它是 `GameStorage` 的「像游戏根」标志文件，投递顺序
 *    影响首启即可玩性）；
 * 3. 语料里没有 `setting.json` 时压缩后缀表**不新增 `json`**（配置件投递只按存在性判，
 *    拉 `json` 进 STORED 会改所有语料的 APK 体积面 —— eraav 零变化的前提）。
 */
class BundledAssetsConfigFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `setting_json 在随包配置名单里`() {
        assertTrue("setting.json 必须随包（eraFL 的 UseScopedVariableInstruction 靠它）",
            "setting.json" in stagedConfigFiles)
        assertEquals("emuera.config 必须是首条（GameStorage 的根标志文件）",
            "emuera.config", stagedConfigFiles.first())
        assertEquals("名单不重复", stagedConfigFiles.size, stagedConfigFiles.toSet().size)
    }

    @Test
    fun `语料缺 setting_json 时不改压缩后缀表`() {
        val root = temp.newFolder("corpus")
        File(root, "emuera.config").writeText("ConfigVersion=1\n")
        File(root, "CSV").mkdirs()
        File(root, "CSV/a.csv").writeText("x\n")

        val suffixes = bundledSuffixes(root, listOf("CSV"), stagedConfigFiles)

        assertTrue("配置件在 ⇒ config 后缀进表（旧口径保留）", "config" in suffixes)
        assertFalse("setting.json 缺席 ⇒ json 不许进表（否则十六款语料的 json 条目全翻 STORED）",
            "json" in suffixes)
    }

    @Test
    fun `setting_json 存在时也只加 config 后缀`() {
        val root = temp.newFolder("corpus2")
        File(root, "emuera.config").writeText("ConfigVersion=1\n")
        File(root, "setting.json").writeText("{\"UseScopedVariableInstruction\":true}\n")
        File(root, "CSV").mkdirs()
        File(root, "CSV/a.csv").writeText("x\n")

        val suffixes = bundledSuffixes(root, listOf("CSV"), stagedConfigFiles)

        assertTrue("config 后缀仍进表", "config" in suffixes)
        assertFalse("setting.json 自带也不把 json 拉进全局表", "json" in suffixes)
        assertEquals("setting.json 只是配置件，不改语料目录口径", setOf("parts", "report", "db", "csv", "config"), suffixes)
    }
}
