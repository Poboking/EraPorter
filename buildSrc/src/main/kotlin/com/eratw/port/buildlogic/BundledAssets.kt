package com.eratw.port.buildlogic

import java.io.File

/**
 * 随包要递归落盘的语料目录（与 `GameAssetInstaller.DATA_DIRS` 同源，顺序也一致）。
 *
 * `plugins/` 是**运行期**读的，不是编译期：`ERB/SYSTEM.ERB:96-97` 的
 * `MAP_FROMXML CSV_MAP,LOADTEXT("plugins/tw_csv_chs.xml")` 在每次新开局跑一遍
 * （`@INIT_NG_OR_LOAD`），`plugins/schema.xml`+`bbas_*.xml` 供 `DT_FROMXML`。
 * 少了这个目录 `LOADTEXT` 读到空串 → `MAP_FROMXML` 在位置 0 抛
 * 「XML 解析错误」→ 开局直接死在 `@INIT_NG_OR_LOAD`（2026-10-22 真机实证）。
 * 只有 1.3 MB，全量随包。
 *
 * `bad/` 是 BADAPPLE 彩蛋的**文本帧**（不是图片）：`ERB/TITLE.ERB:123-158` 的 `@BADAPPLE`
 * 每帧 `LOADTEXT("bad/bad_apple{count}.txt")`（count 1..6573）。目录不在白名单时 LOADTEXT
 * 得空串，DEMO 空帧全速循环——真机上表现为「首页被清空 + 高频抖动」（2026-10-22
 * DevTools 实证：displayLines 里 `<font face='黑体'></font></p>` 空帧行）。55 MB / 6,572 个
 * 小 txt，全量随包；首启解包文件数因此 +6,572（684 MiB / 3,683 文件的已知口径相应放大）。
 *
 * @param includeBadFrames false = `-PeratwSkipBadFrames=1`：`bad/` 只服务已关闭的演示，不随包（省 44.6 MB）
 */
fun stagedDataDirs(includeBadFrames: Boolean): List<String> = buildList {
    add("CSV")
    add("resources")
    add("sound")
    add("plugins")
    if (includeBadFrames) add("bad")
}

/**
 * 随包的游戏根配置文件（一个字节都不改，按原相对路径落 staging 根）。
 *
 * - `emuera.config`：原版 `Program.ExeDir + "emuera.config"`（`ConfigData.cs:33`），也是
 *   `GameStorage.GAME_MARKER` 判「像游戏根」的标志文件；`default.config` / `fixed.config` 是原版三层
 *   配置链的只读输入（`ConfigData.cs:481-493`）。
 * - `setting.json`：原版 `JSONConfigData` 的 `<gameRoot>/setting.json`（core-vm
 *   `JsonSetting.FILE_NAME` 同值）。eraFL 发行包**自带**它
 *   （`{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":true}`，
 *   `C:\game\eraFL\setting.json` 96 B，2026-12-10 取证）；eraTW/eraAV 系语料没有这个文件，
 *   `UseScopedVariableInstruction` 由语料里有没有 `VARI`/`VARS` 自适应裁决
 *   （core-vm `ScopedVariableSwitch`）—— 所以这一条**必须允许缺席**：
 *
 *   **缺文件 ⇒ 一个字节都不 stage，也不许造空文件**（staging 侧是 `File.isFile` 判据，
 *   见 `StageGameAssetsTask.stage()` 的配置段；空的 setting.json 会让
 *   `JsonSetting.loadGameDir` 读成「文件在、键全缺」，把「语料自适应」这条路堵掉，
 *   等于用 0 B 覆盖了引擎的缺省裁决）。运行期读到「文件不存在」才是原版
 *   `JSONConfigData.cs:13` 的缺省语义。
 *
 * 设备侧投递口径 = **只拷一次**（`GameAssetInstaller.plan()` 的 `ROOT_CONFIG_FILES` 循环）：
 * 玩家在游戏内改写过的值不许被新版 APK 抹掉。
 */
val stagedConfigFiles = listOf("emuera.config", "default.config", "fixed.config", "setting.json")

/**
 * `ERB/` 下**运行期按相对路径直接读**的数据文件后缀（源码 `.ERB`/`.ERH` 永不随包）。
 *
 * 判据是语料里的真实调用点，不是「文件看起来像数据」（eraFL 4.981-dev 取证，2026-12-10）：
 * - `xml`：`ERB/口上/<角色>/KOJO_K*.xml` —— `SYSTEM/FL_INIT_LOADER.ERB:120-135` 的
 *   `@KOJO_XML_REGISTER` 每角色 `EXISTFILE(XML_PATH)` + `LOADTEXT`；`@KOJO_DEFINE_K99`
 *   走 `ENUMFILES("ERB/TRAIN/CLOSE_COMBAT/99_戦闘メッセージ","KOJO_K99_COMBAT*")` 的分片形态；
 *   `QUEST/` 下的地图定义也是 `.xml`+`.txt` 一对（`GMAPEDIT_IMPORT_MAPDATA`，
 *   `DEBUGMENU/MAPEDITER/MAPEDIT.ERB:430-471` 的 `LOADTEXT @"%PATH%/%fileName%.xml"`）。
 * - `txt`：同一对里的地图格子文本（`LOADTEXT @"%path%/%fileName%.txt"`），语料注释亦写明
 *   「2ファイルの名称は拡張子を除いて一致している必要がある」。缺 `.txt` 时地图数据半边空。
 *
 * 有意**不**随包：`.xlsx`（口上エディタ的源表，运行期零读点）、`.csv`
 * （`ERB/EQUIP/data*.csv` 是编辑器数据，全语料无 LOADTEXT/LOADDATA 调用点）、
 * 无后缀的 readme、`.ERB_`/`._ERB` 备份件 —— 与「整目录塞进去」相比省 0.4 MiB 并挡住源码面。
 *
 * 压缩口径不在这张表里决定：aapt2 的 `noCompress` 只按**后缀**全局匹配，所以 ERB 的 xml/txt
 * 跟着 `bundledSuffixes` 的全局表走（现状两张都在表里，实测 eraFL 包内 254 条全 STORED；
 * 唯一 DEFLATE 的是后缀 `erd` 的 ERD 表，287 B 无所谓）。
 */
val erbRuntimeSuffixes: Set<String> = setOf("xml", "txt")

/**
 * 游戏根里**除语料四类目录之外**、运行期按相对路径直读的数据目录（存在才随包，缺了不告警）。
 *
 * `XML/`：eraFL 系的技能/敌人/素質表，`SYSTEM/FL_INIT_LOADER.ERB:17-74` 的
 * `@SKILL_XML_LOAD` 在**开局装载期**逐条 `LOADTEXT "XML/SKILL_LIFE.xml"` /
 * `ENUMFILES("XML","SKILL_BATTLE*")` + `XML_DOCUMENT`；缺目录时 `LOADTEXT` 得空串 ⇒
 * `XML_GET`/XML_DOCUMENT 在位置 0 抛「解析错误:缺少根元素」，开局直接中止
 * （与 `plugins/tw_csv_chs.xml` 缺目录同一类死法，见 [stagedDataDirs] 的 MAP_FROMXML 段）。
 *
 * 为什么不并进 [stagedDataDirs]：那张表是「每款语料都必须有」的面，缺目录要 `warn`；
 * 而 `XML/` 只有 eraFL 系语料才有，eraTW 系没有 —— 并进去等于给所有其它档刷假告警。
 */
val runtimeDataDirs: List<String> = listOf("XML")

/** [runtimeDataDirs]/[erbRuntimeSuffixes] 的合并判据（`.ERD` 数据表另算，见 StageGameAssetsTask 的 2b 段）。 */
fun isRuntimeDataFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in erbRuntimeSuffixes

/**
 * 字体后缀**永不** STORED：`.ttf` 1.1 MB 压缩后 0.35 MB，而 `Typeface.createFromAsset`
 * 吃压缩条目完全正常（实测 noCompress 加 ttf 会让 debug 包从 3.92 MiB 涨到 5.32 MiB，白涨 1.4 MB）。
 * 语料目录里现在没有这些后缀，写死这张表是防将来某个 `resources` 子目录塞进字体时静默掉口径。
 */
val alwaysCompress = setOf("ttf", "otf", "ttc", "woff", "woff2")

/**
 * aapt2 的 `--no-compress` **只有「按后缀匹配」一种口径**，所以后缀表必须来自真实要随包的目录：
 * 手写一份会在语料新增 `.als`（CSV 里已有 19 个）或 `.xlsx` 时静默漏掉，条目掉进 DEFLATE，
 * 首启解包因此拿不到 `openFd` 长度、幂等判定退化成「存在即跳过」。
 *
 * 配置期扫一遍是 3,451 次文件名读取（几十毫秒）。三类特殊情况一起处理：
 * - **无后缀文件**（真语料 18 个零字节 `sound/游戏bgm/<地名>/bgm` 标记）：后缀匹配够不着，
 *   于是把**文件名本身**也塞进 noCompress（aapt2 拿它当后缀比，路径以 `bgm` 结尾就命中）；
 *   命中不了也只回退到 DEFLATE，`inspect_apk.py` 会把这类条目单独列出来。
 * - **分片清单 `program.parts` 与自述报告 `package.report`**：条目只有几十字节，
 *   但 STORED 之后 `AssetManager.openFd` 能直接拿到长度，解包侧的字节对账不用退化成
 *   「目标存在即视为已装」，所以一并写进后缀表。
 * - **预置库 `db`**：`-PeratwSeedQolDb` 把出包期建好的 `qol_data.db` 叠进 staging 的
 *   `plugins/`，而它**不在游戏根里**，靠「真实语料 plugins/ 里恰好有一个 0 B 的
 *   qol_data.db」扫出 `db` 后缀是侥幸——语料哪天清掉这个占位文件，预置库就掉进 DEFLATE，
 *   首启解包拿不到 `openFd` 长度、540 KB 级的库还要多一次 inflate。固定进表才不受语料形状影响。
 * - 字体后缀（[alwaysCompress]）反向挡掉：`.ttf` 压缩后省 0.7 MB，`createFromAsset` 照常吃。
 * - **`ERB/` 与 [runtimeDataDirs] 里的 `xml`**：这两个目录不在 [stagedDataDirs] 里（源码面要
 *   按后缀筛，见 [erbRuntimeSuffixes]），扫不到就漏进表；而 `xml` 与 `plugins/` 下的 xml 同口径
 *   必须 STORED —— 解包侧靠 `openFd` 拿长度做「字节数对账」，掉 DEFLATE 就退化成
 *   「目标非零即已装」，换代同长改字形的 xml 永远修不回来（见 GameAssetInstaller.needsCopy）。
 *   `txt` 这里不额外加：语料 `CSV/` 下只要有一个 .txt 它就已经在表里（现状如此），
 *   `bad/` 那 6,573 件 55 MB 文本帧的 STORED/DEFLATE 口径由既有表决定、不在本波改动面
 *   —— 这里只补 `xml`（ERB/XML 两个目录都不在 [stagedDataDirs] 里扫不到）。
 *
 * @param gameRoot 本次随包的游戏根（null = 无游戏根形态，返回空表）
 * @param dataDirs [stagedDataDirs] 的结果
 * @param configFiles [stagedConfigFiles]
 */
fun bundledSuffixes(gameRoot: File?, dataDirs: List<String>, configFiles: List<String>): Set<String> {
    val root = gameRoot ?: return emptySet()
    val found = sortedSetOf("parts", "report", "db")
    dataDirs.forEach { name ->
        val dir = File(root, name)
        if (dir.isDirectory) {
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                val suffix = f.name.substringAfterLast('.', "")
                if (suffix.isEmpty()) {
                    // 无后缀：用文件名本身当 noCompress 后缀（见上面第二条）
                    if (f.name.length <= 32 && f.name.all { c -> c.isLetterOrDigit() || c in "._-" }) {
                        found += f.name.lowercase()
                    }
                } else if (suffix.length <= 8 && suffix.all { it.isLetterOrDigit() }) {
                    val key = suffix.lowercase()
                    if (key !in alwaysCompress) found += key
                }
            }
        }
    }
    // 配置件只按「后缀 config」进表（emuera.config/default.config/fixed.config 的共用后缀）。
    // `setting.json` 的 `json` **有意不进表**：设备侧配置件投递只按**存在性**判（
    // GameAssetInstaller.plan() 的 ROOT_CONFIG_FILES，needed = !target.isFile），不做字节数对账，
    // 压缩口径对它没有语义影响；而把 `json` 拉进全局 noCompress 会让十六款语料里所有 json 条目
    // 一起从 DEFLATE 翻成 STORED（APK 体积与 package.report 的 no-compress-suffixes 列跟着变），
    // 那是另一条面，不在本波改动范围。
    configFiles.forEach { name -> if (File(root, name).isFile) found += "config" }
    // ERB/ 与 XML/ 的运行期数据文件：只认 xml（见上面最后一条口径），且只在真有该后缀时才加
    // —— 表要跟着真实随包面走，不能不随包还声明（inspect_apk.py 会按表逐条查 STORED）。
    val runtimeRoots = runtimeDataDirs.map { File(root, it) } + File(root, "ERB")
    if (runtimeRoots.any { hasAnyFileWithSuffix(it, "xml") }) found += "xml"
    return found
}

/** [dir] 下（递归）是否存在后缀为 [suffix] 的文件；目录不存在即 false。 */
private fun hasAnyFileWithSuffix(dir: File, suffix: String): Boolean {
    if (!dir.isDirectory) return false
    return dir.walkTopDown().any { it.isFile && it.name.substringAfterLast('.', "").lowercase() == suffix }
}
