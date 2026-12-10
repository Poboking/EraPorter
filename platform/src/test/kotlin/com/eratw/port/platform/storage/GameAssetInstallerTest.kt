package com.eratw.port.platform.storage

import com.eratw.port.android.ModRt2Paths
import com.eratw.port.core.loader.BootMetadata
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 首启解包器（M8-ASSETSINSTALL）—— APK assets 树用临时目录顶替，纯 JVM 跑，不建 `Context`。
 *
 * 钉的是 [GameAssetInstaller] 的七条对外契约：
 * 1. assets 里没有 `erbc.v1` 时**一个文件都不碰**（不能凭空造目录，否则 `GameStorage` 的根选择会误判）；
 * 2. 单条 `program.erbc` 与侧车一起落盘，并按侧车声明的 `program-sha256` 核对；
 * 3. 分片按 `program.parts` 的**行序**拼接（不是文件名字典序）；
 * 4. SHA 不配对：清中间文件、抛可读错误，**旧产物保留**（上一版配对可降级）；
 * 5. 配对事务：program/meta 任一步失败，整对回滚到上一版（不留「新 program + 旧 meta」）；
 *    回滚本身出岔子时按**收集式**逐条尽力恢复，未恢复项计数并点名（`回滚收集式` 一组用例）；
 * 6. 幂等：第二次全跳过，目标被截断则重拷；`emuera.config` 永不覆盖；
 * 7. 历史出厂值迁移：只改「值仍等于随包旧值」的键，一次性标记后不再执行
 *    （迁移一组见 [GameAssetInstallerMigrationTest]）。
 *
 * 第 10 例拿 core 自己的 [BootMetadata] 编码器当 oracle：解包器读的「第 3 行头部」
 * 与侧车格式必须同源，core 换写法时这条会先红。
 */
class GameAssetInstallerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var assetsRoot: File
    private lateinit var gameRoot: File

    @org.junit.Before
    fun setUp() {
        assetsRoot = temp.newFolder("assets")
        gameRoot = File(temp.newFolder("files"), "eratw")
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    @Test
    fun `assets 里没有产物时一个文件都不碰`() {
        val result = install()

        assertEquals(0, result.copiedFiles)
        assertEquals(0, result.copiedBytes)
        assertFalse("不能凭空造产物目录", File(gameRoot, "erbc.v1").exists())
    }

    @Test
    fun `分片清单为空时报可读错误`() {
        asset("erbc.v1/program.parts", "\n  \n".toByteArray())

        val e = assertThrows(AssetInstallException::class.java) { install() }

        assertTrue("要指名是清单的问题：${e.message}", e.message!!.contains("空清单"))
        assertFalse(File(gameRoot, "erbc.v1/program.erbc").exists())
    }

    @Test
    fun `单条产物与侧车一起落盘并核对 sha`() {
        val program = bytes(300_000, seed = 1)
        asset("erbc.v1/program.erbc", program)
        asset("erbc.v1/program.meta", meta(sha256(program)).toByteArray())

        val result = install()

        assertEquals(2, result.copiedFiles)
        assertTrue("侧车声明了 program-sha256 就必须核对通过", result.programSha256Verified)
        assertArrayEquals(program, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertFalse("中间文件不能留", File(gameRoot, "erbc.v1/program.erbc.tmp").exists())
    }

    @Test
    fun `分片按清单行序拼接而不是文件名字典序`() {
        // 名字字典序是 partA/partB/partZ，清单行序是 Z/A/B —— 目标必须是 Z+A+B。
        val z = bytes(1_000, seed = 7)
        val a = bytes(2_000, seed = 11)
        val b = bytes(500, seed = 13)
        asset("erbc.v1/program.partZ.erbc", z)
        asset("erbc.v1/program.partA.erbc", a)
        asset("erbc.v1/program.partB.erbc", b)
        val manifest = listOf("program.partZ.erbc" to z, "program.partA.erbc" to a, "program.partB.erbc" to b)
            .joinToString(separator = "\n", postfix = "\n") { "${it.first}\t${it.second.size}" }
        asset("erbc.v1/program.parts", manifest.toByteArray())
        asset("erbc.v1/program.meta", meta(sha256(z + a + b)).toByteArray())

        val progress = mutableListOf<GameAssetInstaller.Progress>()
        val result = install(progress = progress)

        assertTrue(result.programSha256Verified)
        assertArrayEquals(z + a + b, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals(
            listOf("erbc.v1/program.partZ.erbc", "erbc.v1/program.partA.erbc", "erbc.v1/program.partB.erbc"),
            progress.take(3).map { it.label },
        )
        assertEquals(4, progress.last().total)
    }

    @Test
    fun `sha 不配对时清中间文件抛可读错误且旧产物保留`() {
        val program = bytes(50_000, seed = 3)
        asset("erbc.v1/program.erbc", program)
        // 声明的是一份完全不同的哈希（配对错，打包期就该挡住，这里兜住「推错一组」）。
        asset("erbc.v1/program.meta", meta("0".repeat(64)).toByteArray())

        val e = assertThrows(AssetInstallException::class.java) { install() }

        assertTrue("要点名不配对：${e.message}", e.message!!.contains("不配对"))
        assertFalse("首次安装本无旧产物，坏文件不能凭 rename 留盘", File(gameRoot, "erbc.v1/program.erbc").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.erbc.tmp").exists())
        assertFalse("回滚后不得残留备份", File(gameRoot, "erbc.v1/program.erbc.bak").exists())
        assertFalse("配对没通过，侧车也不该落地", File(gameRoot, "erbc.v1/program.meta").exists())
    }

    /**
     * 2026-10-22 审查修正的钉子：**旧产物是「上一版配对」，SHA 失败不许删它**。
     * 上一版实现 `target.delete()` 删的正是旧产物（rename 尚未执行），注释还说
     * 「删掉刚落的目标」——把可降级状态破坏掉。
     */
    @Test
    fun `sha 不配对时上一版配对保留`() {
        // 第一版装好（配对成立）。
        val v1 = bytes(30_000, seed = 41)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        install()

        // 第二版资产自相矛盾（program 与侧车声明不符）→ 触发整对重装 → SHA 失败。
        val v2 = bytes(60_000, seed = 43)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta("0".repeat(64)).toByteArray())

        val e = assertThrows(AssetInstallException::class.java) { install() }
        assertTrue("要点名不配对：${e.message}", e.message!!.contains("不配对"))

        // 盘上回到 v1 配对：program 与侧车都是旧版，无任何中间/备份残留。
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals(sha256(v1), BootMetadata.parse(File(gameRoot, "erbc.v1/program.meta").readText()).programSha256)
        assertFalse(File(gameRoot, "erbc.v1/program.erbc.tmp").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.erbc.bak").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.meta.bak").exists())
    }

    /**
     * 配对事务的另一半：中途失败（本例 meta 资产「存在但打不开」）必须整对回滚。
     * 上一版实现没有事务，会留下「新 program + 旧 meta」；若新旧 meta 字节数恰好相同，
     * 下一轮字节相符双双跳过，错配就永久化。
     */
    @Test
    fun `中途失败回滚到上一版配对`() {
        val v1 = bytes(30_000, seed = 51)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        install()

        // 第二版配对正确，但 meta 资产打不开（fileSize 拿得到、openFile 抛不了）——
        // 模拟「拷贝进行到一半 IO 断掉」的事故形态。
        val v2 = bytes(70_000, seed = 53)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val broken = FailOpenTree(DirAssetTree(assetsRoot), failPath = "erbc.v1/program.meta")

        val e = assertThrows(AssetInstallException::class.java) { install(broken) }
        assertTrue("要点名缺资产：${e.message}", e.message!!.contains("program.meta"))

        // 整对回到 v1：不许出现「新 program + 旧 meta」。
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals(sha256(v1), BootMetadata.parse(File(gameRoot, "erbc.v1/program.meta").readText()).programSha256)
        assertFalse(File(gameRoot, "erbc.v1/program.erbc.tmp").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.meta.tmp").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.erbc.bak").exists())
        assertFalse(File(gameRoot, "erbc.v1/program.meta.bak").exists())
    }

    /**
     * 回滚是**收集式**的（W5-misc 第 2 条之二）：一条恢复失败不许终止剩余恢复。
     *
     * 旧写法在恢复循环里对第一条 `renameTo` 失败直接 `throw`，于是剩下所有 `.bak` 永远留在
     * 原地 —— 真实事故形态（磁盘满 / fd 耗尽）下 program 恢复成功、meta 没恢复，盘上就是
     * 「新 program + 旧 meta」这类半套配对，而下一轮解包的兜底只认单个 target，屏上看不到
     * 是谁没回来。判据三条：
     * 1. 能恢复的**全都**恢复（本例 2 份备份坏 1 份，另一份必须回到目标名）；
     * 2. 未恢复项**逐条**写进异常文案（点名绝对路径 + `1/2` 计数）；
     * 3. 原始失败仍是 cause 链上的那一个（屏上先要看得见的还是「这一轮为什么失败」）。
     *
     * 为什么走注入口：纯 JVM 临时目录里 `renameTo` **不会**失败（同卷改名成功率高到造不出
     * false），真机路径传的是缺省实现。注入参数 `restore` 只为这一条判据存在。
     */
    @Test
    fun `回滚收集式：一条失败不带走其余备份`() {
        val dir = temp.newFolder("rollback")
        val goodTarget = File(dir, "program.erbc")
        val goodBak = File(dir, "program.erbc.bak").apply { writeText("旧 program") }
        val badTarget = File(dir, "program.meta")
        val badBak = File(dir, "program.meta.bak").apply { writeText("旧 meta") }
        // 本轮已 rename 就位的新产物（回滚第一步要把它让位）
        goodTarget.writeText("新 program")
        badTarget.writeText("新 meta")
        val cause = IllegalStateException("拷贝进行到一半 IO 断掉")

        val thrown = GameAssetInstaller(DirAssetTree(assetsRoot), gameRoot).rollbackPairTargets(
            LinkedHashMap<File, File>().apply {
                put(goodTarget, goodBak)
                put(badTarget, badBak)
            },
            cause,
            restore = { bak, target ->
                // 只有 meta 那一条恢复失败（磁盘满那一档的形状），program 照常改名
                if (bak == badBak) false else bak.renameTo(target)
            },
        )

        assertArrayEquals(
            "第一条恢复失败绝不能带走其余备份（半套配对就是这条 bug 的产物）",
            "旧 program".toByteArray(),
            goodTarget.readBytes(),
        )
        assertFalse("恢复成功的备份应当改名走，不留 .bak", goodBak.exists())
        assertTrue("失败的备份留在原地，由下一轮开头的恢复逻辑兜底", badBak.isFile)
        assertTrue(
            "有未恢复项时必须包成 AssetInstallException（实际 ${thrown.javaClass.simpleName}）",
            thrown is AssetInstallException,
        )
        val msg = thrown.message!!
        assertTrue("要点名未恢复的那一条：$msg", msg.contains(badBak.absolutePath))
        assertTrue("要写出未恢复计数：$msg", msg.contains("1/2"))
        assertTrue("原始失败要留在文案里：$msg", msg.contains("IO 断掉"))
        assertSame("cause 链必须是原始失败本身（首个失败），不是新造的异常", cause, thrown.cause)
    }

    /** 回滚干净 ⇒ 原样交回原始失败：不许给一条本来可读的失败再套一层壳。 */
    @Test
    fun `回滚干净时抛的还是原始失败`() {
        val dir = temp.newFolder("rollback-clean")
        val target = File(dir, "program.erbc")
        val bak = File(dir, "program.erbc.bak").apply { writeText("旧") }
        target.writeText("新")
        val cause = IllegalStateException("原始失败")

        val thrown = GameAssetInstaller(DirAssetTree(assetsRoot), gameRoot)
            .rollbackPairTargets(linkedMapOf(target to bak), cause)

        assertSame(cause, thrown)
        assertArrayEquals("旧".toByteArray(), target.readBytes())
        assertFalse(bak.exists())
    }

    /** 没有备份（本轮还没 rename 就失败）⇒ 原样交回，且不许碰盘上的目标文件。 */
    @Test
    fun `没有备份时回滚是 no-op`() {
        val dir = temp.newFolder("rollback-empty")
        val target = File(dir, "program.erbc").apply { writeText("上一版") }
        val cause = IllegalStateException("规划阶段就失败")
        val thrown = GameAssetInstaller(DirAssetTree(assetsRoot), gameRoot)
            .rollbackPairTargets(emptyMap(), cause)
        assertSame(cause, thrown)
        assertArrayEquals("上一版".toByteArray(), target.readBytes())
    }

    /** 备份自己没了（被人删 / 上一轮之后手抖清过）不算「未恢复」：没东西可恢复。 */
    @Test
    fun `备份缺失不计进未恢复项`() {
        val dir = temp.newFolder("rollback-missing-bak")
        val target = File(dir, "program.erbc")
        val bak = File(dir, "program.erbc.bak") // 故意不建
        val cause = IllegalStateException("原始失败")
        val thrown = GameAssetInstaller(DirAssetTree(assetsRoot), gameRoot)
            .rollbackPairTargets(linkedMapOf(target to bak), cause, restore = { _, _ -> false })
        assertSame("没有 .bak 就没有未恢复项，不该造出回滚异常", cause, thrown)
    }

    @Test
    fun `第二次全跳过而目标被截断后重拷`() {
        val program = bytes(40_000, seed = 5)
        asset("erbc.v1/program.erbc", program)
        asset("erbc.v1/program.meta", meta(sha256(program)).toByteArray())

        assertEquals(2, install().copiedFiles)

        val second = install()
        assertEquals("已在位就不该再写", 0, second.copiedFiles)
        assertEquals(2, second.skippedFiles)
        assertEquals(0L, second.copiedBytes)
        assertFalse("没有拷贝就没有可核对的产物", second.programSha256Verified)

        // 截断 = 上一轮被打断的残留：字节数对不上就重拷，侧车随 program 一起换。
        File(gameRoot, "erbc.v1/program.erbc").writeBytes(program.copyOf(10))
        val third = install()
        assertEquals(2, third.copiedFiles)
        assertTrue(third.programSha256Verified)
        assertArrayEquals(program, File(gameRoot, "erbc.v1/program.erbc").readBytes())
    }

    @Test
    fun `用户改过的 emuera_config 不被覆盖`() {
        asset("emuera.config", "ConfigVersion=1\nUseKeyMacro=YES\n".toByteArray())
        val userConfig = File(gameRoot, "emuera.config").apply {
            gameRoot.mkdirs()
            writeText("ConfigVersion=1\nUseKeyMacro=NO\n") // 与资产内容不同、长度也不同
        }

        val result = install()

        assertEquals("配置只拷一次", 0, result.copiedFiles)
        assertEquals("ConfigVersion=1\nUseKeyMacro=NO\n", userConfig.readText())
    }

    // ------------------------------------------------------------------
    // 配置件投递：`emuera.config` / `setting.json` 同一条「只拷一次」语义
    // （2026-12-10 eraFL `setting.json` 随包；core-vm `JsonSetting.loadGameDir` 真读它）
    // ------------------------------------------------------------------

    @Test
    fun `setting_json 盘上缺席时落一份且第二轮零动作`() {
        val bytes = "{\"UseScopedVariableInstruction\":true}\n".toByteArray()
        asset("setting.json", bytes)

        val first = install()
        val target = File(gameRoot, "setting.json")

        assertEquals("包里有、盘上没有 ⇒ 只落这一份", 1, first.copiedFiles)
        assertArrayEquals(bytes, target.readBytes())
        assertEquals("第二轮一个字节都不该重写", 0, install().copiedFiles)
        assertFalse("中间文件不能留", File(gameRoot, "setting.json.tmp").exists())
    }

    @Test
    fun `用户改过的 setting_json 不被覆盖`() {
        asset("setting.json", "{\"UseScopedVariableInstruction\":true}\n".toByteArray())
        // 原版设置对话框（`JSONConfigData.Save()`）回写过的盘上文件：内容不同、长度也不同。
        val player = File(gameRoot, "setting.json").apply {
            gameRoot.mkdirs()
            writeText("{\"UseScopedVariableInstruction\":false,\"UseNewRandom\":true}\n")
        }

        val result = install()

        assertEquals("配置只拷一次", 0, result.copiedFiles)
        assertEquals(
            "玩家改过的开关不许被新版 APK 抹掉",
            "{\"UseScopedVariableInstruction\":false,\"UseNewRandom\":true}\n",
            player.readText(),
        )
    }

    /**
     * eraTW/eraAV 这类「语料根本没有 setting.json」的包：资产里没有这条 ⇒ 一个字节都不许写，
     * 更不许造 0 B 空文件（空文件会让 `JsonSetting.loadGameDir` 读成「文件在、键全缺」，
     * 把 core 侧「语料含 VARI ⇒ 自适应开启」那条路堵掉，等于用 0 B 覆盖引擎的缺省裁决）。
     */
    @Test
    fun `包内没有 setting_json 时不凭空造空文件`() {
        asset("erbc.v1/program.erbc", bytes(1_000, seed = 131))
        asset("erbc.v1/program.meta", meta(null).toByteArray())

        install()

        assertFalse("资产里没有这条就不许出现在游戏根", File(gameRoot, "setting.json").exists())
    }

    @Test
    fun `配置件投递名单与 buildSrc 的随包配置名单逐条同源`() {
        val source = File("../buildSrc/src/main/kotlin/com/eratw/port/buildlogic/BundledAssets.kt")
        assertTrue("找不到 BundledAssets.kt：" + source.path, source.isFile)
        val line = source.readText().lineSequence()
            .firstOrNull { it.trimStart().startsWith("val stagedConfigFiles") }
            ?: error("BundledAssets.kt 里读不到 stagedConfigFiles")
        val staged = Regex("\"([^\"]+)\"").findAll(line).map { it.groupValues[1] }.toList()

        // 随包名单比投递名单宽：`default.config` / `fixed.config` 是原版三层配置链的只读输入
        // （`ConfigData.cs:481-493`），随包只为「包里有原件」，解包器历史上不投递它们
        // （那两份进不了游戏内改写面，本波不动这条面）。判据因此写成：**投递面 ⊆ 随包面**，
        // 且重叠部分的顺序逐条一致 —— 少一条 = 包里有、盘上没有；
        // 多一条 = 每次冷启都在找一个不存在的资产。
        assertTrue(
            "设备侧投递名单必须是随包名单的子集：" + staged + " 里没有 " + GameAssetInstaller.ROOT_CONFIG_FILES,
            staged.containsAll(GameAssetInstaller.ROOT_CONFIG_FILES),
        )
        assertEquals(
            "重叠部分的顺序必须与随包名单一致（emuera.config 必须先于 setting.json）",
            staged.filter { it in GameAssetInstaller.ROOT_CONFIG_FILES },
            GameAssetInstaller.ROOT_CONFIG_FILES,
        )
        assertEquals("首条必须是 GameStorage 的根标志文件", "emuera.config", GameAssetInstaller.ROOT_CONFIG_FILES.first())
        assertEquals(
            "文件名与 core-vm JsonSetting.FILE_NAME 必须逐字同值",
            com.eratw.port.core.config.JsonSetting.FILE_NAME,
            GameAssetInstaller.SETTING_FILE,
        )
    }

    /**
     * 缺键补齐的主钉（2026-10-31 玩家报告 ×5 的根因）：0.2.0 时代装的 gameRoot 没有
     * `VALID EXTENSIONS FOR LOADTEXT AND SAVETEXT:xml,txt,json`（语料 `emuera.config:73`），
     * 升级 app 后 4.980 语料的 `LOADTEXT("plugins/tw_csv_chs.xml")` 在白名单缺 `xml` 时
     * 读回空串、开局中止。修复 = 升级路径上把「资产有、盘上缺」的键追加进旧配置。
     */
    @Test
    fun `升级时旧配置缺的新键被补齐且已有键不被改值`() {
        // 第一版：带 BOM 的旧配置（老包没有白名单行）。
        asset("emuera.config", "\uFEFFConfigVersion=1\nUseKeyMacro=YES\n".toByteArray())
        install()
        val config = File(gameRoot, "emuera.config")

        // 第二版资产：同一键改了值 + 新增了白名单行（模拟「新包新增键」）。
        asset(
            "emuera.config",
            "\uFEFFConfigVersion=1\nUseKeyMacro=NO\nVALID EXTENSIONS FOR LOADTEXT AND SAVETEXT:xml,txt,json\n"
                .toByteArray(),
        )
        val second = install()

        assertEquals("升级轮不该重拷任何文件（配置存在即跳过）", 0, second.copiedFiles)
        assertEquals(
            "新键要补进来，已有键的玩家值不能被资产覆盖",
            "\uFEFFConfigVersion=1\nUseKeyMacro=YES\nVALID EXTENSIONS FOR LOADTEXT AND SAVETEXT:xml,txt,json\n",
            config.readText(),
        )
        assertFalse("补齐后不许残留中间文件", File(gameRoot, "emuera.config.tmp").exists())

        // 幂等：第三轮不再追加第二份。
        install()
        assertEquals(
            "重复启动不许把同一键追加两遍",
            1,
            config.readText().lines().count { it.startsWith("VALID EXTENSIONS FOR LOADTEXT AND SAVETEXT") },
        )
    }

    @Test
    fun `盘上配置已有键时资产同键行不追加`() {
        asset("emuera.config", "UseKeyMacro=NO\n".toByteArray())
        val config = File(gameRoot, "emuera.config").apply {
            gameRoot.mkdirs()
            writeText("UseKeyMacro=YES\n")
        }

        install()

        assertEquals("已有键（哪怕值不同）不许追加第二份", "UseKeyMacro=YES\n", config.readText())
    }

    /** 注释行、无冒号行、空行都不算键；只有注释行与无冒号行的资产 ⇒ 无可补 ⇒ 零写入。 */
    @Test
    fun `注释行与无分隔符行不参与缺键补齐`() {
        asset("emuera.config", "; 注释\nConfigVersion\n".toByteArray())
        val config = File(gameRoot, "emuera.config").apply {
            gameRoot.mkdirs()
            writeText("UseKeyMacro=YES")
        }

        install()

        assertEquals("没有缺失键就不许写盘（含行尾也不许动）", "UseKeyMacro=YES", config.readText())
    }

    /** 非 UTF-8 的盘上配置（原版回落 shift_jis 的日文另存）不重写 —— 重写等于替玩家换码页。 */
    @Test
    fun `非 UTF-8 配置整份跳过不重写`() {
        // 「フウント」的 windows-31j 字节（0x83 0x74 0x83 0x87 0x83 0x93 0x83 0x67），严格 UTF-8 解不开。
        val sjis = byteArrayOf(
            0x83.toByte(), 0x74.toByte(),
            0x83.toByte(), 0x87.toByte(),
            0x83.toByte(), 0x93.toByte(),
            0x83.toByte(), 0x67.toByte(),
        )
        asset("emuera.config", "UseKeyMacro=YES\n".toByteArray())
        val config = File(gameRoot, "emuera.config").apply {
            gameRoot.mkdirs()
            writeBytes(sjis)
        }

        install()

        assertArrayEquals("非 UTF-8 配置一个字节都不许动", sjis, config.readBytes())
    }

    /** 盘上配置不以换行结尾且缺键：补齐前先补一个换行，新键行不得黏在旧值行尾。 */
    @Test
    fun `无换行结尾的配置补键前先补行尾换行`() {
        asset(
            "emuera.config",
            "ConfigVersion=1\nVALID EXTENSIONS FOR LOADTEXT AND SAVETEXT:xml,txt,json\n".toByteArray(),
        )
        val config = File(gameRoot, "emuera.config").apply {
            gameRoot.mkdirs()
            writeText("UseKeyMacro=YES") // 无换行结尾
        }

        install()

        assertEquals(
            "新键行必须从新行开始",
            "UseKeyMacro=YES\nVALID EXTENSIONS FOR LOADTEXT AND SAVETEXT:xml,txt,json\n",
            config.readText(),
        )
    }

    @Test
    fun `CSV resources sound plugins 四个目录递归落盘`() {
        val chara = bytes(1_200, seed = 17)
        val nested = bytes(300, seed = 19)
        val image = bytes(4_096, seed = 23)
        val sound = bytes(8_192, seed = 29)
        val pluginXml = "<map><p><k>a</k><v>b</v></p></map>".toByteArray()
        asset("CSV/Chara.csv", chara)
        asset("CSV/sub/Nested.csv", nested)
        asset("resources/img/title.png", image)
        asset("sound/bgm.ogg", sound)
        asset("plugins/tw_csv_chs.xml", pluginXml)

        val result = install()

        assertEquals(5, result.copiedFiles)
        assertArrayEquals(chara, File(gameRoot, "CSV/Chara.csv").readBytes())
        assertArrayEquals(nested, File(gameRoot, "CSV/sub/Nested.csv").readBytes())
        assertArrayEquals(image, File(gameRoot, "resources/img/title.png").readBytes())
        assertArrayEquals(sound, File(gameRoot, "sound/bgm.ogg").readBytes())
        assertArrayEquals(pluginXml, File(gameRoot, "plugins/tw_csv_chs.xml").readBytes())
    }

    /**
     * `plugins/` 是**运行期**读的，不是随包装饰：`ERB/SYSTEM.ERB:96-97` 的
     * `MAP_FROMXML CSV_MAP,LOADTEXT("plugins/tw_csv_chs.xml")` 在 `@INIT_NG_OR_LOAD`
     * 里每局跑一遍。少了它 `LOADTEXT` 得空串，`MAP_FROMXML` 在位置 0 抛
     * 「XML 解析错误」，开局直接中止（2026-10-22 真机 4.980 实证）。
     *
     * `bad/` 同理是**运行期**读的：`ERB/TITLE.ERB:123-158` 的 `@BADAPPLE` 每帧
     * `LOADTEXT("bad/bad_apple{count}.txt")`（1..6573）。少了它 DEMO 空帧全速循环，
     * 真机上首页被清空 + 高频抖动（2026-10-22 DevTools 实证空帧行）。
     *
     * `ERB/` 只随包**运行期数据文件**（缺 ERD 表时用户变量第 3 个下标不能用字符串指定，
     * 运行期直接 CodeEE，2026-11-03 真机 4.981 新游戏实证；缺 xml/txt 时 `@KOJO_XML_REGISTER`
     * 抛「指定的路径存在错误」，eraFL 2026-12-10 实证），不随 ERB 源码。
     *
     * `XML/` 是 eraFL 系的技能/敌人表（`@SKILL_XML_LOAD` 开局 LOADTEXT/ENUMFILES）：缺目录时
     * `XML_DOCUMENT` 在位置 0 抛「缺少根元素」，与 plugins/ 缺目录同一类死法。
     */
    @Test
    fun `DATA_DIRS 覆盖运行期读的 plugins 目录`() {
        assertTrue(
            "DATA_DIRS 缺 plugins/：首启不会解包 MAP_FROMXML 要读的 XML",
            GameAssetInstaller.DATA_DIRS.contains("plugins"),
        )
        assertTrue(
            "DATA_DIRS 缺 bad/：首启不会解包 BADAPPLE 要读的文本帧",
            GameAssetInstaller.DATA_DIRS.contains("bad"),
        )
        assertTrue(
            "DATA_DIRS 缺 XML/：首启不会解包 @SKILL_XML_LOAD 要读的技能/敌人表",
            GameAssetInstaller.DATA_DIRS.contains("XML"),
        )
        assertEquals(
            "CSV/resources/sound/plugins/bad/ERB/XML 七类语料目录不许被顺手删掉",
            listOf("CSV", "resources", "sound", "plugins", "bad", "ERB", "XML"),
            GameAssetInstaller.DATA_DIRS,
        )
    }

    @Test
    fun `压缩条目拿不到大小时目标存在即跳过`() {
        asset("CSV/Chara.csv", bytes(700, seed = 31))
        val tree = DirAssetTree(assetsRoot, hideSizes = true)

        assertEquals(1, install(tree).copiedFiles)
        assertEquals("压缩条目不能为了比大小再解压一遍", 0, install(tree).copiedFiles)
        assertEquals(700L, File(gameRoot, "CSV/Chara.csv").length())
    }

    @Test
    fun `压缩条目目标被截成 0 字节后重拷`() {
        val csv = bytes(700, seed = 41)
        asset("CSV/Chara.csv", csv)
        val tree = DirAssetTree(assetsRoot, hideSizes = true)

        assertEquals(1, install(tree).copiedFiles)
        // 解包途中被杀留下的空壳：文件在、长度 0。压缩条目拿不到资产长度，
        // 旧判据「存在即已装」会让这个空壳永久留存 —— 2026-10-31 真机 8 份
        // `XML_DOCUMENT … 缺少根元素` 的现场就是 LOADTEXT 读到了这种壳。
        val target = File(gameRoot, "CSV/Chara.csv")
        target.writeBytes(ByteArray(0))

        assertEquals("0 字节目标必须重拷", 1, install(tree).copiedFiles)
        assertArrayEquals(csv, target.readBytes())
    }

    @Test
    fun `零字节 STORED 标记每次都不重拷`() {
        // sound/ 下 18 个零字节 bgm 标记是真·空文件，且是 STORED（fileSize 报 0）：
        // 「0 字节就重拷」这条只对压缩条目成立，不能顺手把它们拖成每次启动都写一遍。
        asset("sound/bgm01.ogg", ByteArray(0))

        assertEquals(1, install().copiedFiles)
        assertEquals("零字节是合法长度，不是残缺", 0, install().copiedFiles)
        assertEquals(0L, File(gameRoot, "sound/bgm01.ogg").length())
    }

    @Test
    fun `侧车头部解析与 core 编码器同源`() {
        val program = bytes(4_096, seed = 37)
        val sha = sha256(program)
        val metaText = meta(sha)
        // oracle：core 自己的读侧解析出同一个声明；且头部就落在前 4 KiB 内（解包器只读这么多）。
        assertEquals(sha, BootMetadata.parse(metaText).programSha256)
        assertTrue(metaText.indexOf("program-sha256") in 0 until GameAssetInstaller.HEADER_BYTES)
        asset("erbc.v1/program.erbc", program)
        asset("erbc.v1/program.meta", metaText.toByteArray())

        val result = install()

        assertTrue("解包器读到的声明必须与 core 逐字相同", result.programSha256Verified)
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // RT2-B③：内置 Kotlin 载体 manifest 的专用投递步骤
    // ------------------------------------------------------------------

    private fun builtinManifestAsset(name: String = "eratw.family.manifest") =
        "mods/rt2/$name"

    @Test
    fun `内置RT2 manifest首启落盘且第二轮幂等`() {
        val payload = "RT2MANIFEST/3\n@meta\nS61\n/\n".toByteArray()
        asset(builtinManifestAsset(), payload)

        val first = install()
        val target = File(gameRoot, builtinManifestAsset())

        assertEquals("只落内置 manifest 这一个文件", 1, first.copiedFiles)
        assertArrayEquals(payload, target.readBytes())
        assertEquals("第二轮一个字节都不该重写", 0, install().copiedFiles)
    }

    @Test
    fun `内置manifest内容变了但长度相同也按字节重拷`() {
        // needsCopy 只比长度：这条就是钉住「专用步骤必须逐字节对账」的反向证明。
        val a = ByteArray(200) { 'A'.code.toByte() }
        val b = ByteArray(200) { 'B'.code.toByte() }
        asset(builtinManifestAsset(), a)
        install()
        asset(builtinManifestAsset(), b)

        val result = install()

        assertEquals("同长换内容仍须重拷", 1, result.copiedFiles)
        assertArrayEquals(b, File(gameRoot, builtinManifestAsset()).readBytes())
    }

    @Test
    fun `没有内置manifest资产时mods目录一个文件都不建`() {
        val result = install()

        assertEquals(0, result.copiedFiles)
        assertFalse("旧包没有这条资产就该零接触", File(gameRoot, "mods").exists())
    }

    @Test
    fun `玩家导入的同目录文件不被内置投递覆盖或清理`() {
        val player = File(gameRoot, "mods/rt2/player.manifest").apply {
            parentFile?.mkdirs()
            writeBytes("player-owned".toByteArray())
        }
        asset(builtinManifestAsset(), "builtin".toByteArray())

        install()

        assertArrayEquals("玩家文件不许被碰", "player-owned".toByteArray(), player.readBytes())
        assertTrue("非后缀条目不投递", !File(gameRoot, "mods/rt2/readme.txt").exists())
        assertArrayEquals("内置条目照常落盘", "builtin".toByteArray(), File(gameRoot, builtinManifestAsset()).readBytes())
    }

    @Test
    fun `mods子树不进文件级摘要且普通语料照旧进表`() {
        assertFalse(
            "内置 manifest 靠专用步骤逐字节对账，不进摘要",
            GameAssetInstaller.recordedInDigest("mods/rt2/eratw.family.manifest"),
        )
        assertFalse("玩家导入的 mod 也不该被摘要当成包内容", GameAssetInstaller.recordedInDigest("mods/player.ERB"))
        assertTrue("普通语料目录的摘要口径不变", GameAssetInstaller.recordedInDigest("CSV/_Rename.csv"))
    }

    // ------------------------------------------------------------------
    // RT2-ERBM：.erbm 容器两件套随包投递（双后缀扩面）
    // ------------------------------------------------------------------

    @Test
    fun `内置RT2容器erbm首启落盘且二轮幂等`() {
        val erbm = ByteArray(561) { ((it * 13 + 7) and 0xff).toByte() }
        asset("mods/rt2/eratw.demo.erbm", erbm)

        val first = install()
        val target = File(gameRoot, "mods/rt2/eratw.demo.erbm")

        assertEquals("只落 .erbm 这一个文件", 1, first.copiedFiles)
        assertArrayEquals(erbm, target.readBytes())
        assertEquals("第二轮一个字节都不该重写", 0, install().copiedFiles)
    }

    @Test
    fun `容器与manifest两件套一起投递且玩家同目录文件不碰`() {
        // 双后缀必须都在投递面：装配侧判据「每容器必有同包名 manifest」，缺一边就旁路/整包拒。
        asset("mods/rt2/eratw.demo.manifest", "RT2MANIFEST/3".toByteArray())
        asset("mods/rt2/eratw.demo.erbm", ByteArray(64) { it.toByte() })
        val playerErbm = File(gameRoot, "mods/rt2/player.erbm").apply {
            parentFile?.mkdirs()
            writeBytes("player-owned".toByteArray())
        }
        val playerManifest = File(gameRoot, "mods/rt2/player.manifest").apply {
            writeBytes("player-manifest".toByteArray())
        }

        val result = install()

        assertEquals("两件套各落一份", 2, result.copiedFiles)
        assertArrayEquals("玩家 .erbm 不许被碰", "player-owned".toByteArray(), playerErbm.readBytes())
        assertArrayEquals("玩家 manifest 不许被碰", "player-manifest".toByteArray(), playerManifest.readBytes())
    }

    @Test
    fun `erbm容器不进文件级摘要`() {
        assertFalse(
            "内置容器同走专用步骤逐字节对账，不进摘要",
            GameAssetInstaller.recordedInDigest("mods/rt2/eratw.demo.erbm"),
        )
    }

    @Test
    fun `平台侧内置资产形状常量与app侧装配口径同源`() {
        // 形状常量已收敛到 :mod-host 的 ModRt2Paths（app 与 platform 都从这里取，禁止再各写一份字面量）。
        assertEquals("mods/" + ModRt2Paths.RT2_MANIFEST_DIR_NAME, GameAssetInstaller.BUILTIN_RT2_ASSET_DIR)
        assertEquals(ModRt2Paths.MANIFEST_EXTENSION, GameAssetInstaller.BUILTIN_RT2_SUFFIX)
        val assembly = File("../app/src/main/kotlin/com/eratw/port/android/ModRuntimeAssembly.kt")
        assertTrue("找不到 ModRuntimeAssembly.kt：${assembly.path}", assembly.isFile)
        val source = assembly.readText()
        assertTrue(
            "app 侧 rt2 子目录名必须转取自 ModRt2Paths",
            source.contains("const val RT2_MANIFEST_DIR_NAME: String = ModRt2Paths.RT2_MANIFEST_DIR_NAME"),
        )
        assertTrue(
            "app 侧后缀必须转取自 ModRt2Paths",
            source.contains("const val MANIFEST_EXTENSION: String = ModRt2Paths.MANIFEST_EXTENSION"),
        )
    }

    private fun install(
        tree: GameAssetTree = DirAssetTree(assetsRoot),
        progress: MutableList<GameAssetInstaller.Progress>? = null,
    ): GameAssetInstaller.Result =
        GameAssetInstaller(tree, gameRoot).install { progress?.add(it) }

    private fun asset(rel: String, bytes: ByteArray) {
        File(assetsRoot, rel).apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }
    }

    /** 侧车文本：用 core 的编码器写，头部两行（engine / program-sha256）由它保证。 */
    private fun meta(programSha: String?): String =
        BootMetadata().withHeader(programSha256 = programSha).encodeText()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }

    /** 可复现的伪随机字节（不用 kotlin.random：core 层禁用同一套 API，测试也保持一致口径）。 */
    private fun bytes(size: Int, seed: Int): ByteArray =
        ByteArray(size) { ((it * 31 + seed * 7) and 0xff).toByte() }

    /**
     * 临时目录当 assets 根：路径按 `/` 分，[fileSize] 取真实文件长度（等价 STORED 条目）。
     * [hideSizes] 模拟压缩条目（`AssetManager.openFd` 必抛 → 拿不到长度）。
     */
    private class DirAssetTree(
        private val root: File,
        private val hideSizes: Boolean = false,
    ) : GameAssetTree {

        override fun openFile(path: String): InputStream? {
            val file = File(root, path)
            return if (file.isFile) file.inputStream() else null
        }

        override fun listDir(path: String): List<String> {
            val dir = File(root, path)
            return if (dir.isDirectory) dir.list().orEmpty().sorted() else emptyList()
        }

        override fun fileSize(path: String): Long? {
            if (hideSizes) return null
            val file = File(root, path)
            return if (file.isFile) file.length() else null
        }
    }

    /**
     * 「[fileSize] 拿得到、[openFile] 打不开」——模拟真机上资产条目存在但流打开失败的
     * 事故形态（zip 损坏 / fd 耗尽）。注意 [GameAssetInstaller] 的存在性判定先看
     * [fileSize]，所以这里必须两个方法口径不一致才能触发「拷贝进行中缺资产」。
     */
    private class FailOpenTree(
        private val inner: GameAssetTree,
        private val failPath: String,
    ) : GameAssetTree {

        override fun openFile(path: String): InputStream? =
            if (path == failPath) null else inner.openFile(path)

        override fun listDir(path: String): List<String> = inner.listDir(path)

        override fun fileSize(path: String): Long? = inner.fileSize(path)
    }

    // ------------------------------------------------------------------
    // 压缩条目的内容对账（STORAGE-1 第二刀：`-PeratwErbcCompress` 包的解包侧契约）
    //
    // 压缩条目拿不到字节数（[DirAssetTree.hideSizes] 模拟 `openFd` 必抛），判重拷从
    // 「字节数对账」退化成「非零即已装」——覆盖安装时旧程序会被永远留在盘上（重切包
    // 没抬号时版本号也判不出来，0.2.44-71d → 0.2.44-88c 实际发生）。判式改按两侧
    // 侧车头部声明的 program-sha256 对账，见 [GameAssetInstaller.compressedPairStale]。
    // 这组用例把四个方向 + 回落口径钉死。
    // ------------------------------------------------------------------

    /** 压缩口径：整棵树按「`fileSize` 拿不到长度」的 DEFLATE 条目对待。 */
    private fun compressedTree(): DirAssetTree = DirAssetTree(assetsRoot, hideSizes = true)

    /** 带版本号的解包（C-1：随包解包传本机 versionCode，摘要跟着这个数落盘）。 */
    private fun installWithVersion(tree: GameAssetTree, version: Long): GameAssetInstaller.Result =
        GameAssetInstaller(tree, gameRoot, recordDataVersion = version).install { }

    @Test
    fun `压缩产物在盘上版本落后时强制重拷`() {
        // 第一版：v1 装盘，摘要标 1。
        val v1 = bytes(30_000, seed = 61)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        installWithVersion(DirAssetTree(assetsRoot), 1)
        assertEquals(1L, GameAssetInstaller.readDataDigest(gameRoot)!!.version)

        // 第二版：内容换掉、条目按压缩口径（拿不到字节数），包版本 2 > 盘上 1 ⇒ 必须重拷。
        val v2 = bytes(60_000, seed = 62)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val result = installWithVersion(compressedTree(), 2)

        assertTrue("版本落后就必须重拷产物", result.copiedFiles >= 2)
        assertTrue(result.programSha256Verified)
        assertArrayEquals(v2, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals("摘要要跟着推到新版本", 2L, GameAssetInstaller.readDataDigest(gameRoot)!!.version)
    }

    @Test
    fun `压缩条目同版但侧车 sha 不同时重拷（重切包未抬号）`() {
        val v1 = bytes(30_000, seed = 71)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        installWithVersion(DirAssetTree(assetsRoot), 1)

        // 重切包没抬号（版本号还是 1）但内容换了：版本号判不出来，侧车 sha 判得出来。
        // 0.2.44-71d → 0.2.44-88c 覆盖安装就栽在这里 —— 旧 erbc 被留下，语料修复全部落空。
        val v2 = bytes(50_000, seed = 72)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val result = installWithVersion(compressedTree(), 1)

        assertTrue("同版不同内容必须重拷", result.copiedFiles >= 2)
        assertTrue(result.programSha256Verified)
        assertArrayEquals(v2, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals("版本号不因内容漂移而虚高", 1L, GameAssetInstaller.readDataDigest(gameRoot)!!.version)
    }

    @Test
    fun `压缩条目同版同内容零成本快路径`() {
        val v1 = bytes(30_000, seed = 75)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        installWithVersion(DirAssetTree(assetsRoot), 1)

        // 同一版再走一遍（内容逐字节相同）：sha 相同 ⇒ 一个字节都不动。
        val result = installWithVersion(compressedTree(), 1)

        assertEquals(0, result.copiedFiles)
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
    }

    @Test
    fun `盘上版本更新时不把压缩条目盖回旧包`() {
        // 镜像数据包已把盘推到 3；随后装一个更旧的包（v2 资产、版本号 2）——不许回盖。
        val v1 = bytes(30_000, seed = 81)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        installWithVersion(DirAssetTree(assetsRoot), 3)

        val v2 = bytes(60_000, seed = 82)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val result = installWithVersion(compressedTree(), 2)

        assertEquals(0, result.copiedFiles)
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
    }

    @Test
    fun `没有摘要的旧盘按侧车 sha 自愈重拷`() {
        // C-1 之前的盘：文件在、摘要不在。sha 判据不依赖版本号 ⇒ 照样判出内容不同并重拷，
        // 拷完写出完整摘要、下一轮回到快路径（首轮「不强制防白拷」挂账的残余面就此关闭）。
        val v1 = bytes(30_000, seed = 91)
        File(gameRoot, "erbc.v1").mkdirs()
        File(gameRoot, "erbc.v1/program.erbc").writeBytes(v1)
        File(gameRoot, "erbc.v1/program.meta").writeText(meta(sha256(v1)))

        val v2 = bytes(60_000, seed = 92)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val result = installWithVersion(compressedTree(), 2)

        assertTrue(result.copiedFiles >= 2)
        assertArrayEquals(v2, File(gameRoot, "erbc.v1/program.erbc").readBytes())
        assertEquals("自愈后摘要落地", 2L, GameAssetInstaller.readDataDigest(gameRoot)!!.version)
    }

    @Test
    fun `APK 侧车未声明 sha 时压缩条目保持非零即跳过`() {
        // 侧车没声明 sha（"-"）⇒ 无法判内容 ⇒ 保持旧口径（非零即已装），不凭空重拷。
        val v1 = bytes(30_000, seed = 95)
        File(gameRoot, "erbc.v1").mkdirs()
        File(gameRoot, "erbc.v1/program.erbc").writeBytes(v1)
        File(gameRoot, "erbc.v1/program.meta").writeText(meta(sha256(v1)))

        val v2 = bytes(50_000, seed = 96)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(null).toByteArray())
        val result = installWithVersion(compressedTree(), 2)

        assertEquals(0, result.copiedFiles)
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
    }

    @Test
    fun `STORED 条目继续按字节数对账不受版本漂移影响`() {
        val v1 = bytes(10_000, seed = 101)
        asset("erbc.v1/program.erbc", v1)
        asset("erbc.v1/program.meta", meta(sha256(v1)).toByteArray())
        installWithVersion(DirAssetTree(assetsRoot), 1)

        // v2 与 v1 字节数相同、内容不同：STORED 口径仍只按字节数对账（同长即跳过），
        // 内容对账的门只对压缩条目开——STORED 的换版检测本来就是字节数，不叠加。
        val v2 = bytes(10_000, seed = 102)
        asset("erbc.v1/program.erbc", v2)
        asset("erbc.v1/program.meta", meta(sha256(v2)).toByteArray())
        val result = installWithVersion(DirAssetTree(assetsRoot), 2)

        assertEquals(0, result.copiedFiles)
        assertArrayEquals(v1, File(gameRoot, "erbc.v1/program.erbc").readBytes())
    }
}
