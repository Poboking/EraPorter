package com.eratw.port.android

import com.eratw.port.core.compile.PatchCompiler
import com.eratw.port.core.loader.ModPatchLoader
import com.eratw.port.core.mod.ModDx3AssetMap
import com.eratw.port.core.mod.PatchImportTranscoder
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.platform.storage.ModStore
import com.eratw.port.modapi.ModApi
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipException

/**
 * R7-C5 导入链（CONTRACT-R7-C §2/C5）：SAF 选 `.ERB`/`.ERH`/口上 zip 包 → zip 解包成
 * 条目源（[ModZip]）→ [ModStore.save] 源留档 → [PatchCompiler] 设备端编译 →
 * 补丁产物落 `mods/` 的 `.patch`（与 [ModPatchLoader.PATCH_EXTENSION] 的装载扫描口径对齐）。
 *
 * 源文本解码（[ModSourceCodec]）：严格 UTF-8 试解、解不动回落 CP932——社区口上文件
 * 几乎全是 Shift-JIS 编码（原版 `EncodingHandler.cs:37-40` 同口径）。
 *
 * ## ADR-011：编译只发生在导入动作里
 *
 * 本类是**全仓唯一的 PatchCompiler 调用点**：编译、base 产物装载（mmap）、侧车解析
 * 全部发生在 [import]（用户点击导入后的后台线程动作）里。[SettingsActivity] 的导入动作
 * （R7-D1 任务①起的宿主）与 [com.eratw.port.android.GameHost] 的装载链之外，任何启动
 * 路径（[com.eratw.port.android.MainActivity] 的 onCreate / startGameOrDemo）不得引用
 * 本类与 [PatchCompiler]——M2-4 起导入链**进口即转码**：窗口补丁编译产物经
 * [PatchImportTranscoder] 转成零基线 Module（`mods/rt2/<packageId>.erbm`）与 RT2
 * manifest（同目录单向配对），运行期只走模块链（[ModChainAssembly] → linker → plan
 * → 会话）；`kojo-imports.patch` 并集产物随窗口模型退役。L5 起存量旧 `.patch` 在 ⑤′
 * 相位用盘上留档源二次进入本链转成同形三件套，成功且读回校验通过后才删旧档
 * （[LegacyPatchMigrator]，CONTRACT-RT2-M2LEGACY）。
 *
 * ## 全或无（不变量 I5）
 *
 * 本次导入产物落盘与读回校验是主流程的最后一步：编译失败 / 转码拒绝 / 编码失败都不落
 * 产物（源 `.ERB` 照契约顺序先落盘留档，那是编译输入，不是产物）。容器与 manifest 各自走
 * tmp+rename；落盘失败时临时文件已清理，同名旧产物原样保留。其后的 ⑤′ 存量迁移是
 * fail-closed 的独立相位：失败只保留旧 `.patch` 并上警告，绝不回退本次导入的 [ModImportOutcome.Imported]。
 *
 * ## 三态失败（契约 C5 出口判据①）
 *
 * 每一步的异常**分步接住**并折成 [ModImportOutcome.Failed]：
 * 1. 源文件落盘（[ModStore.save]）→ STORAGE；
 * 2. base 上下文读取（[BaseCompileContextSource.read]）→ STORAGE；
 * 3. 编译（[PatchCompiler.compile] 的 [PatchCompiler.PatchCompileException] / require）→ COMPILE；
 * 4. 转码（[PatchImportTranscoder.transcode] 的 require）→ COMPILE；
 * 5. 容器 / manifest 编码与落盘 + 写读往返校验 → COMPILE / STORAGE / IDENTITY。
 *
 * 未预料的异常走 [ModImportFailureKind.UNEXPECTED]（带异常类名，禁静默）。
 *
 * ## 资源面（导入包可携带，Lane BH）
 *
 * 口上 zip 除了 `.ERB`/`.ERH` 源，还可以带**模块资源目录**：条目名形如
 * `"<来源目录名>.assets/"`（来源目录名 = 模块包作者源码里的 `PACKAGE_ID`，例如
 * `modgen pack-mod` 的产物），相对路径原样当资源名，落点一律**重挂**到本端算出的
 * `mods/rt2/<packageId>.assets/`（`packageId` = 本次**编译产物**的包标识，等于 manifest
 * 里的值，绝不从文件名/条目名反推；读取侧 = `core-vm` 的 `ModResourceStore`，名字规则与
 * 4 MiB / 16 MiB 上限同源，作者可用 `tools/modgen` 的 `check-mod` 自检）。
 *
 * - 来源目录名 / 相对资源名非法：**跳过 + WARN**（进 [ImportedPatchDetail.parseWarnings]，
 *   不静默、不让整包失败；重挂不放松名字校验，`..`/绝对路径/控制字符仍被挡）；
 * - **重挂后跨来源同名冲突：整包拒导**（STORAGE 失败面点名冲突资源名与两个来源目录名，
 *   绝不后写盖先写）；
 * - 发生重挂时汇总一条 WARN 说明来源目录名；
 * - 超单文件/超单包上限：**整面资源不导入** + WARN（比运行期更严，见 [ModImportAssets]）；
 * - 原子落盘 + 重复导入按「包级替换」（新资源面整目录替换旧面）；任何失败零半套残留；
 * - **纯资源包导入（MODDX3-A3 一期解锁）**：0 个 `.ERB`/`.ERH` + ≥1 条可收下（合法名 +
 *   限额内）的 `<来源目录名>.assets/` 条目 + zip 根带可信 `eratw-pack.json`（schema=1 且
 *   `packageId` 合法）的 zip，按**载体形态**（manifest-only，无 `.erbm`）单独成包导入：
 *   manifest 由包元数据派生（`RT2MANIFEST/4`，零 [ManifestCodec] 改动；`packageId` =
 *   [assetPackageIdFor]，显示名 = 自述包名），资源照旧重挂到 `mods/rt2/<packageId>.assets/`。
 *   载体在链接期被五步链跳过（`ModChainAssembly` 单向配对只压「每 `.erbm` 必须有 manifest」
 *   这一个方向）；孤儿 GC 以「`.sources` 空名单」识别载体形态（普通导入的 `.sources` 恒
 *   非空，导入崩溃残留不可能命中此形）。三判据缺一（无可收下资源 / 无可信包元数据）维持
 *   既有失败面（`zipNoEntriesFormat` / 素材包指路），fail-closed；成品包导入（zip 自带
 *   `.manifest` + `.erbm`）仍是另一份导入合同，另行立项。
 *
 * @param modStore 源 `.ERB` 的存储面（platform 已建好的 [ModStore]，只调用不修改）。
 * @param baseSource base 编译上下文读取口（生产 = [ProductionBaseCompileContextSource]）。
 * @param gameRoot 游戏根（[ModStore.modsDirFor] 的同源口径；base 上下文也从这里读）。
 */
class ModImportController(
    internal val modStore: ModStore,
    internal val baseSource: BaseCompileContextSource,
    internal val gameRoot: File,
    /**
     * 调用方（UI 线程）读好的第三方代码装载总闸快照（task-179），仅用于成功页的代码闸提示
     * （[ImportedPatchDetail.codeGateHint]）。缺省 true = 读不到就当开：宁缺一条提示，也不许
     * 误报「总闸关着」把玩家引到错误的修复动作上。放在构造器而不是 [import] 形参，是为了
     * 不改那条已入 detekt baseline 的长签名（改签名会让整条存量违例重新上闸）。
     */
    private val codeGateEnabled: Boolean = true,
    /**
     * 进度出口（UI 线程外的唯一回传口）：每进入一个相位 / 推进一项就发一发
     * [ModImportProgress]。null = 不需要进度（重编路径，以及既有单测）——整条链零开销。
     *
     * 放在构造器而不是 [import] 形参，是为了不把那条已入 detekt baseline 的长签名再拉长
     * （与 [codeGateEnabled] 同一条口径）。
     */
    private val onProgress: ((ModImportProgress) -> Unit)? = null,
    /**
     * 协作式取消令牌（B1）：每次导入新建一个，由宿主（UI 线程）与导入线程共享。
     *
     * 非 null 时相位边界会检查取消（[ModImportProgressTracker.enter]），导入链在进入写盘段
     * 时调 [ModImportCancellation.seal] 关闭窗口。null = 不可取消（SAF 之外的无 UI 入口：
     * 重编、市场桥重尝、既有单测）——整条链零开销。
     *
     * 与 [onProgress] 同一条口径放在构造器而不是 [import] 形参：不改那条已入 detekt
     * baseline 的长签名。
     */
    private val cancellation: ModImportCancellation? = null,
    /**
     * 批次级进度出口（B2）：每项开跑前报一次「第 [index] 个 / 共 [total] 个」（1 起算）。
     *
     * 与 [onProgress] 互补而不是重复：那个说「这一包走到哪个相位」，这个说「整批走到哪一包」。
     * null = 不报（重编 / 单包导入 / 既有单测，零开销）——与 [onProgress] 同一条口径放构造器：
     * 不改那条已冻结的长签名。
     */
    private val onBatchItem: ((index: Int, total: Int) -> Unit)? = null,
    /**
     * 批导入的共享编译上下文（D2）：非 null = 本实例是**某一批的项视图**，base 上下文 /
     * 符号表 / 换名字典按 [ModBatchCompileCache] 的现盘戳复用；null = 单包导入，逐项现读
     * （行为与 D2 之前逐字相同、零开销）。
     *
     * 与 [onProgress] / [cancellation] / [onBatchItem] 同一条口径放在构造器：不改那条已入
     * detekt baseline 的长签名。
     */
    internal val sharedCompile: ModBatchCompileCache? = null,
) {

    /**
     * 执行一次导入：排序 → 源落盘 → 读 base 上下文 → 编译 → 身份预检 → 产物落盘
     * → ⑤′ 存量 `.patch` 迁移（删除相位）。主链任何失败都折成 [ModImportOutcome.Failed]
     * （不向上抛；调用方是 Android 线程，拿到结果直接渲染）；⑤′ 迁移失败是独立相位，
     * 只保留旧档并上警告，不回退本次导入成功（[LegacyPatchMigrator]）。
     *
     * [copy] 是壳层在起线程前取好的当前语言文案表（照 `UpdateCopy` 的口径：纯层不碰
     * SharedPreferences，语言随调用进线程）；缺省只为所有权外的既有单测留（对拍
     * [ModImportCopy.ZH]，消息逐字同形）。
     */
    fun import(
        files: List<PickedModFile>,
        copy: ModImportCopy = ModImportCopy.ZH,
        /** 调用方（UI 线程）读好的 Mod 运行总闸状态；仅用于成功页状态说明。 */
        modRuntimeEnabled: Boolean = true,
        /**
         * 存量 `.patch` 迁移相位的递归闸：迁移器二次进入本链时置 false，防止无限递归与
         * 重复删除。生产调用恒缺省 true（导入期自动迁移）；只有 [LegacyPatchMigrator] 的
         * `writePackage` 回调显式传 false。见 ⑤′ 段（CONTRACT-RT2-M2LEGACY）。
         */
        legacyMigrationEnabled: Boolean = true,
        /**
         * 包清单的可选显式收窄声明（`pack.json` 的 `overrideFunctions`；市场面透传，
         * SAF 直选无清单即缺省 `null`）。`null` = 未声明 ⇒ 覆盖名单按「模块函数名 ∩
         * base 函数名（事件名除外）」自动推导；非 `null` = 声明须与实际可覆盖集逐一
         * 相等，否则本次导入 COMPILE 失败（人话点名差在哪）。语义见
         * [PatchImportTranscoder.OverrideInputs] 的 `allowList`。
         */
        declaredOverrides: List<String>? = null,
        /**
         * 加密 zip 的解压密码（壳层在「上次导入返回 [ModImportFailureKind.PASSWORD]」后
         * 让玩家输入再重试）。null = 没密码：碰到加密包直接返回 PASSWORD 失败面，
         * 不做任何猜测性尝试（ZipCrypto 的 1/256 校验字节碰巧命中会解出垃圾）。
         */
        password: String? = null,
        /**
         * 四件套提交的换名原语缝（A1 负控测试注入点）：生产不传（null）⇒ [ModArtifactTransaction.commit]
         * 走它自己的 `moveIntoPlace` 默认；测试传入「第 N 次抛异常」的 move ⇒ 模拟提交中途失败，
         * 验证代码产物面对称恢复。与 `commit` 的 `move` / `Staged.commit` 的 `deleteFile`
         * 同款纯函数参数缝，无全局开关、无环境变量、无测试专用分支。
         */
        fourPieceMove: ((File, File) -> Unit)? = null,
    ): ModImportOutcome {
        if (files.isEmpty()) {
            return ModImportOutcome.Failed(ModImportFailureKind.STORAGE, copy.noFilesPicked)
        }
        // 进度出口（UI 进度条的唯一来源）：相位推进只在本函数与 [compileToModule] 两处发生，
        // 每一处都对应真实工作量——不为「让进度条动起来」插假步。
        val progress = ModImportProgressTracker(onProgress, cancellation)
        progress.enter(ModImportStage.UNPACK, files.size)
        // ---- ⓪ zip 整包展开（2026-11：SAF 现在也收口上 zip 包，解出 .ERB/.ERH 条目当普通源）----
        // 条目 displayName 保留 zip 内相对路径（排序与编译报错定位都用它），落盘留档时才切主名。
        // 原始 zip 字节同时留一份：编译产出 packageId 之后，资源面（[ModImportAssets]）还要
        // 从同包条目里捞 `"<packageId>.assets/"` 前缀的条目（Lane BH，源包顺带资源）。
        val flat = ArrayList<PickedModFile>(files.size)
        val archiveZips = ArrayList<ByteArray>()
        // ERA-A2 收录面：随包角色模板条目（`Chara*.csv`）在此分流，单独落到
        // `mods/rt2/<packageId>.chara/`，绝不进 `flat` 的编译源面（CSV 不是 ERB 语句）。
        val charaTemplates = ArrayList<ModZip.Entry>()
        // 空解包（0 条 .ERB/.ERH）的 zip 延后处置（MODDX3-A3）：它们可能是纯资源包
        // （pack.json + `.assets/` 条目，见 [importWithoutSources] / [importPureAssetPack]），
        // 也可能与口上源混合选择（`.assets/` 条目作本包资源贡献者）。立刻失败会堵死这两条路，
        // 所以先记下、等整个选择的源面定型后再判（失败面逐字不变，见 [emptyUnpackFailure]）。
        val emptyUnpackZips = ArrayList<PickedModFile>()
        // 非 zip 容器（RAR / 7z / tar.gz …）：纯 JVM 解不开（见 [ModArchiveFormats]），
        // 既不进 `flat`（不是 ERB 源）也不静默丢——有可编译源时出告警，整批都是它们时失败。
        val unsupportedArchives = ArrayList<Pair<String, ModArchiveFormats.Format>>()
        for ((pickedIndex, f) in files.withIndex()) {
            progress.advanceTo(pickedIndex)
            if (!ModZip.isZipName(f.displayName)) {
                val format = ModArchiveFormats.of(f.displayName)
                if (format != null) {
                    unsupportedArchives += f.displayName to format
                    continue
                }
                flat.add(f)
                continue
            }
            // 解包结果 + 「这只 zip 实际以哪份字节参与后续资源面」：
            // 普通包就是原件；加密包换成**解密后的明文 zip**（否则 `.assets/` 条目读不出，
            // 资源面会静默少一块——同一份字节喂两处，不留这种缝）。
            var plainZip: ByteArray? = null
            val unpacked = try {
                ModZip.unpack(f.bytes)
            } catch (e: ModZipGuard.Rejected) {
                // 不可信 zip 被闸拒（bomb / 洪泛 / 重名）：单独一类文案点名拒因与读数，
                // 不能与「加密/损坏」的泛化失败面混在一起——玩家要能分辨「包被拒」还是
                // 「包坏了」。拒绝发生在任何落盘之前，盘上零半套产物。
                return failed(ModImportFailureKind.STORAGE, ModZipGuard.rejectMessage(copy, f.displayName, e), e)
            } catch (e: Exception) {
                // 闸门之外的解包失败：加密条目（zip 标准加密位，JDK 不解密）与坏/截断的
                // deflate 流都在读取期抛 ZipException；非 zip 字节在 nextEntry 即抛。
                // 先判是不是**能救的加密包**（WinZip AES / 传统 ZipCrypto，见 [ModZipCrypto]）：
                // 能救且玩家给了密码就解开再走同一条解包闸；救不了/没密码才回到失败面。
                val info = ModZipCrypto.inspect(f.bytes)
                    ?: return failed(
                        ModImportFailureKind.STORAGE,
                        copy.fill(copy.zipUnpackFailedFormat, f.displayName, failureDetailText(e)),
                        e,
                    )
                val pwd = password
                    ?: return failed(
                        ModImportFailureKind.PASSWORD,
                        copy.fill(copy.zipNeedPasswordFormat, f.displayName),
                    )
                val decrypted = try {
                    ModZipCrypto.decryptToPlainZip(f.bytes, pwd)
                } catch (e2: ModZipCrypto.WrongPassword) {
                    return failed(
                        ModImportFailureKind.PASSWORD,
                        copy.fill(copy.zipWrongPasswordFormat, f.displayName, info.schemeLabel),
                        e2,
                    )
                } catch (e2: ModZipGuard.Rejected) {
                    // 解密阶段就按同一把尺早退（炸弹不等打完包才炸堆）。
                    return failed(ModImportFailureKind.STORAGE, ModZipGuard.rejectMessage(copy, f.displayName, e2), e2)
                } catch (e2: Exception) {
                    return failed(
                        ModImportFailureKind.STORAGE,
                        copy.fill(copy.zipUnpackFailedFormat, f.displayName, failureDetailText(e2)),
                        e2,
                    )
                }
                plainZip = decrypted
                try {
                    ModZip.unpack(decrypted)
                } catch (e2: ModZipGuard.Rejected) {
                    return failed(ModImportFailureKind.STORAGE, ModZipGuard.rejectMessage(copy, f.displayName, e2), e2)
                } catch (e2: Exception) {
                    return failed(
                        ModImportFailureKind.STORAGE,
                        copy.fill(copy.zipUnpackFailedFormat, f.displayName, failureDetailText(e2)),
                        e2,
                    )
                }
            }
            archiveZips += (plainZip ?: f.bytes)
            // unpack 已把 ERB/ERH 与 `Chara*.csv` 一起收进来（共用同一趟闸扫描），这里
            // 按 fail-closed 谓词再分一次流：模板进 charaTemplates，只有 ERB/ERH 进 flat。
            // 「空解包」判定仍只看 ERB/ERH（A3 纯资源包载体逻辑的调用前提，逐字不变）。
            val erbEntries = ArrayList<ModZip.Entry>()
            for (entry in unpacked) {
                if (isCharaTemplateCsv(entry.name)) charaTemplates += entry else erbEntries += entry
            }
            if (erbEntries.isEmpty()) {
                emptyUnpackZips += f
                continue
            }
            for (entry in erbEntries) flat.add(PickedModFile(entry.name, entry.bytes, fromArchive = true))
        }
        // ---- ⓪‴ 非 zip 容器 + 空解包路由（整段实现在 ModImportSourceFace.kt）----
        // 解包循环留在本函数：它那两处 `catch (Exception)` 是刻意的失败折返（加密 / 损坏要分面），
        // 收窄就改行为，搬进新文件又会被增量闸算成新增（同载体段的处理口径，见 BOARD 在册）。
        val routed = routeScannedSources(
            scanned = ScannedSources(flat, archiveZips, charaTemplates, emptyUnpackZips, unsupportedArchives),
            copy = copy,
            modRuntimeEnabled = modRuntimeEnabled,
            carrier = { emptyZips, zips, c, enabled -> importWithoutSources(emptyZips, zips, c, enabled) },
        )
        if (routed is SourceScanOutcome.Short) return routed.outcome
        val ready = routed as SourceScanOutcome.Ready
        val sorted = ready.sorted
        val archiveWarnings = ready.warnings

        // ---- ⓪′ 落盘名去重（同名取先 + 告警）----
        // zip 条目名可能带目录层级（`sub/foo.ERB`），落盘留档只留主名（[ModStore] 的
        // 文件名合同禁分隔符）。两份条目主名相同时取**先**到的一份（装载序在前），
        // 后到者跳过并出告警——同一份导入里哪份是「对的」无法判定，静默覆盖更糟。
        val dedupWarnings = ArrayList<String>()
        val deduped = ArrayList<PickedModFile>(sorted.size)
        val seenDiskNames = HashSet<String>()
        for (f in sorted) {
            val diskName = f.diskName
            if (!seenDiskNames.add(diskName)) {
                dedupWarnings += copy.fill(copy.dedupSkippedWarningFormat, f.displayName, diskName)
                continue
            }
            deduped.add(f)
        }

        // ---- ⓪″ 源面累计预算（D4）：源面那一段上限的**实际执行点** ----
        // 解包总闸 [ModImportLimits.ARCHIVE_TOTAL_BYTES]（64 MiB）管的是**整个 zip 的解压量**，
        // 单条目闸 [ModZipGuard.MAX_ENTRY_BYTES]（8 MiB）只管单个文件；一个 60 MiB 的纯源包
        // 能同时满足这两条，却会一次性把几十 MB 源文本拉进堆——那正是 512 MiB 挡位 OOM 的路径。
        // 源预算 [ModImportLimits.SOURCE_TOTAL_BYTES]（16 MiB）是总闸的分项（总闸 = 源 + 媒体），
        // 不是另立一道更严的闸。执行点选在**去重之后**（预算只算最终留档名单，被丢弃的重复
        // 条目不占额度）、**编译之前**（不白编译一遍）。
        val sourceTotalBytes = ModImportLimits.totalBytesOf(deduped.map { it.bytes.size })
        ModImportLimits.sourceBudgetViolation(sourceTotalBytes)?.let { reason ->
            return failed(
                ModImportFailureKind.STORAGE,
                copy.fill(copy.saveSourceFailedFormat, reason),
                IOException(
                    "源面累计 $sourceTotalBytes 字节超过" +
                        " SOURCE_TOTAL_BYTES=${ModImportLimits.SOURCE_TOTAL_BYTES}",
                ),
            )
        }

        // ---- ① 源 .ERB/.ERH 留档的「预校验」与「落盘」分离（A4/A-5 失败语义）----
        // 原实现在编译前 save，编译失败直接 return ⇒ 盘上留档源已被本次（坏）源覆盖，
        // 玩家再对旧包重编会产出新源产物而非原产物，且结果页没有任何「源已变」说明。
        // 编译只用内存里的 deduped 字节（compilePatch 的 `it.text`），不依赖盘上留档，
        // 故把真正落盘挪到编译成功之后：编译失败 = 留档源一个字节未动 = 旧包重编仍产原产物。
        // 但「存储闸」（文件名/空字节/超限）属 fail-fast 校验、不写盘，仍留在编译前，
        // 保持非法文件仍折 STORAGE 而非编译态（沿用既有 saveSourceFailedFormat 文案口径）。
        val preSaveProblem = deduped.firstNotNullOfOrNull { f ->
            val reason = ModStore.validateName(f.diskName)
                ?: if (f.bytes.isEmpty()) {
                    ModStore.REASON_EMPTY
                } else if (f.bytes.size.toLong() > ModStore.MAX_MOD_BYTES) {
                    ModStore.tooLargeReason(f.bytes.size.toLong())
                } else {
                    null
                }
            reason?.let { copy.fill(copy.saveSourceFailedFormat, it) }
        }
        if (preSaveProblem != null) {
            return failed(
                ModImportFailureKind.STORAGE,
                preSaveProblem,
                IOException("源文件未过存储闸（留盘前预校验）"),
            )
        }

        // ---- ②′②③④① 包元数据 + 身份/前置体检 + 编译 + 源留档（整段实现在 ModImportCompilePhase.kt）----
        // 判序：元数据 → C1 身份（台账/同名判据）→ C2 前置依赖体检 → 编译（全仓唯一实现
        // compileToModule）→ 后置源留档（A4/A-5：编译成功后才覆盖盘上留档源）。
        // 存储闸的 fail-fast 预校验仍在上面、不写盘；这里任何失败都在盘上零改动或只改源面前收口。
        val preparedOutcome = prepareAndCompile(deduped, archiveZips, declaredOverrides, copy, progress)
        if (preparedOutcome is PrepareOutcome.Short) return preparedOutcome.outcome
        val prepared = (preparedOutcome as PrepareOutcome.Ready).prepared
        val packMeta = prepared.packMeta
        val built = prepared.built

        // ---- ④′④″④‴ 产物身份复核 + 三面 stage（整段实现在 ModImportStaging.kt）----
        // 顺序：manifest 身份复核 → 读旧版本（落盘前）→ 进 STAGE_ASSETS → **cancellation.seal()**
        // （B1 封印点，全链唯一一次）→ 资源面 → 旁挂媒体面 → 代码产物面。失败时三面暂存树对称回收。
        val stagedOutcome = stageAllFaces(
            StagingInput(built, archiveZips, packMeta),
            copy,
            progress,
            cancellation,
        )
        if (stagedOutcome is StagingOutcome.Short) return stagedOutcome.outcome
        val faces = (stagedOutcome as StagingOutcome.Ready).faces
        val packageId = faces.identity.packageId
        val rt2Dir = faces.identity.rt2Dir
        val versionChange = faces.identity.versionChange
        val assetPlan = faces.asset.plan
        val assetWarnings = faces.asset.warnings
        val mediaPlan = faces.media.plan
        val mediaWarnings = faces.media.warnings
        val codeArtifactPlan = faces.codeArtifactPlan

        // ---- ⑤ 产物落盘（mods/rt2 单向配对）+ 读回校验 ----
        // 同集合重导 = 同 packageId = 同名文件原地替换；异集合并存为不同包。
        // 旧 .patch 的退役不再在这一步直接删（历史实现把删除塞在落盘 try 里、读回校验之前）；
        // 移到下面的 ⑤′ 迁移相位：用盘上留档源重走本链产出同形三件套，成功且读回校验通过
        // 之后才删，失败则旧档原样保留、逐条警告、本次导入照常成功（L5 / RT2-M2LEGACY）。
        val names = FourPieceNames(
            erbm = built.packageId + ModPackageInventory.MODULE_EXTENSION,
            manifest = built.packageId + ModPackageInventory.MANIFEST_EXTENSION,
            sources = built.packageId + ModPackageInventory.SOURCES_EXTENSION,
            fingerprint = built.packageId + ModPackageInventory.FINGERPRINT_EXTENSION,
        )
        val sourcesBytes = ModPackageInventory.sourcesBytes(deduped.map { it.diskName })
        // 内容指纹侧车（Lane O）：与 provenance 同源同序（同一份 deduped 的留档名 + 字节），
        // 供 [ModRecompiler.isUpToDate] 做内容级比对；`.sources` 线格式冻结，不塞哈希。
        val fingerprintBytes = ModSourceFingerprint.bytesFor(deduped)
        // ERA-A3 二期 A：pack.json overrides → 逐包覆盖侧车（派生段落，不碰 zip 收录/min-api 闸）。
        // 字节派生发生在落盘 try 之外（纯计算、已 fail-closed 收敛成空表或合法表），
        // 未采信声明的取证行并入 assetWarnings。
        val assetMapBytes = deriveAssetMapBytes(firstPackJson(archiveZips), packageId, assetWarnings)
        val assetMapName = packageId + ModDx3AssetMap.SIDECAR_EXTENSION

        // ---- ⑤″′ 身份台账侧车（C1，fail-closed，四件套提交之前；实现在 ModImportPersist.kt）----
        // `mods/rt2/<身份>.packid` = 作者自述包名：下一次同作者包重导（哪怕源文件名改了）
        // 据此落回本身份。写失败即整包拒导（它与「这次到底算哪个包」是同一件事，不能只 WARN）；
        // 失败支回收三个暂存面，此时盘上四件套仍是旧版。
        recordIdentityLedger(PersistTarget(built.packageId, rt2Dir), packMeta.packageId, faces, copy)
            ?.let { return it }

        // ---- ⑤‴ 随包角色模板落盘（ERA-A2 收录面，A1 前移到四件套之前）----
        // `mods/rt2/<packageId>.chara/`：packageId 到编译产物定型后才存在（与资源面同源）。
        // 同集合重导 = 同 packageId = 同名目录原地替换：先清旧目录，避免换包后旧模板冒充
        // 本次产物（同 NO 先到先得由装配期 registerTemplate 的 putIfAbsent 兜底，这里只管
        // 盘上不留残）。落盘失败复用既有的「产物落盘失败」文案口径，不新增玩家可见字面量。
        // A1：本相位与下方代码产物 commit 都在四件套提交**之前**做——它们是 fail-closed
        // （失败即整包拒导），放在提交前才能保证「失败 ⇒ 四件套仍是旧版」。四件套事务是本链
        // 最后一个 fail-closed 闸；它之后的侧车/资源/媒体/迁移相位一律 best-effort（只 WARN），
        // 从而消除「已提交再失败仍报已回滚」的整个窗口。
        var charaTemplateEntryCount = 0
        if (charaTemplates.isNotEmpty()) {
            val charaDir = File(rt2Dir, built.packageId + CHARA_TEMPLATE_DIR_SUFFIX)
            try {
                if (charaDir.isDirectory && !charaDir.deleteRecursively()) {
                    throw IOException("无法清理旧角色模板目录：${charaDir.absolutePath}")
                }
                val seenCharaNames = HashSet<String>()
                for (entry in charaTemplates) {
                    val diskName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                    // 多个 zip 混合选择时主名撞车：与源面 deduped 的「先到者胜」同口径。
                    if (!seenCharaNames.add(diskName)) continue
                    ModArtifactIo.saveArtifact(charaDir, diskName, entry.bytes)
                    charaTemplateEntryCount++
                }
            } catch (e: Exception) {
                // 三个暂存面（.assets / 旁挂媒体 / 代码产物）都要随失败回收：媒体面 ④″ 已建出
                // `<pkg>.media.tmp-<nano>` 临时树，这里漏 discard 就是确定性泄漏——启动残留 GC
                // （ModPackageInventory.gcStagingResidues）只清崩溃残留，且带 24h 时间窗与
                // 「`.media` 清单在场不删」的保守口径，失败相位必须当场 discard、不能指望 GC
                // 兜底。四件套尚未提交，盘上四件套仍是旧版。
                assetPlan.staged?.discard()
                mediaPlan.staged?.discard()
                codeArtifactPlan?.discard()
                val reason = failureDetailText(e)
                return failed(ModImportFailureKind.STORAGE, copy.fill(copy.artifactSaveFailedFormat, reason), e)
            }
        }

        // ---- ⑤‴ 代码产物落盘（ADR-013 D1，A1 前移到四件套之前）----
        // ---- ⑤ 产物落盘（mods/rt2 单向配对）+ 读回校验（实现在 ModImportPersist.kt）----
        // ⑤‴ 代码产物面（A1 前移：失败 = 整包拒导，四件套仍旧版；无 code.mod 时反向清理旧
        // `.codeid`）→ ⑤ 四件一次提交（写序 provenance → 指纹 → manifest → 容器，切换前在 staged
        // 件上验真）→ 失败支：三面 discard + `restoreOnFourPieceFailure` 对称恢复 + 半成品 GC。
        // A2 的 journal BEGIN/COMMIT 在 [ModArtifactTransaction.commit] 内部，本相位不重复实现。
        val fourPiecePayload = FourPiecePayload(names, sourcesBytes, fingerprintBytes, fourPieceMove)
        commitFourPiece(
            PersistCommitInput(built, PersistTarget(built.packageId, rt2Dir), fourPiecePayload, faces),
            copy,
            progress,
        )
            ?.let { return it }
        // ---- ⑤⁗ 覆盖侧车落盘（ERA-A3 二期 A）----
        // 附加面、best-effort：四件套读回校验已过 ⇒ 包可用；侧车写失败只留 WARN、不回退导入成功，
        // 与 ⑤″ 资源面 swap 同口径（不让一张可选侧车的 IO 错误把合法包拒之门外）。
        // 无论有无 overrides 都写（无声明=空表）⇒ 重导覆盖旧侧车，不留陈旧覆盖（fail-closed）。
        try {
            ModArtifactIo.saveArtifact(rt2Dir, assetMapName, assetMapBytes)
        } catch (e: Exception) {
            assetWarnings += "覆盖侧车落盘失败，本次覆盖声明未生效：${failureDetailText(e)}"
        }
        // ---- ⑤″ 资源面 swap（四件套读回校验通过后才动正式名；失败回旧面并留 WARN）----
        var resourceEntryCount = 0
        val stagedAssets = assetPlan.staged
        if (stagedAssets != null) {
            try {
                stagedAssets.commit(rt2Dir)
                resourceEntryCount = stagedAssets.entryCount
            } catch (e: Exception) {
                stagedAssets.discard()
                assetWarnings += copy.fill(copy.resourceCommitFailedFormat, failureDetailText(e))
            }
        }
        // ---- ⑤‴ 媒体资源面落盘（ADR-014 S4）：清单驱动，只删旧清单内、本次不再产出的文件 ----
        commitMedia(mediaPlan, copy, mediaWarnings)

        // ---- ⑤′ 存量 .patch 迁移（删除相位后移，L5 / CONTRACT-RT2-M2LEGACY）----
        // 旧并集补丁 kojo-imports.patch 与旧 per-import .patch 只在「迁移成功 + 三件套读回
        // 校验通过」后删。迁移器枚举盘上留档源（真相源，绝不读 .patch 内容），经 writePackage
        // 回调二次进入本 import 整条编译→转码→落盘链（legacyMigrationEnabled = false 防递归），
        // 产出独立 packageId 的同形三件套——零第二份编译/转码实现。无存量 .patch ⇒ NoLegacy，
        // 本段完全零副作用（逐字节零变化）。失败告警并入 parseWarnings，不拦截本次导入。
        val migrationWarnings = if (legacyMigrationEnabled) {
            progress?.enter(ModImportStage.MIGRATE)
            migrateLegacyPatches(
                modsDir = modStore.modsDir,
                importDiskNames = deduped.map { it.diskName }.toHashSet(),
                copy = copy,
                importInner = { legacyPicked ->
                    import(legacyPicked, copy, modRuntimeEnabled, legacyMigrationEnabled = false)
                },
            )
        } else {
            emptyList()
        }

        // ---- ⑤⁘ 代码闸提示（task-179）：本次带了代码产物时，把「下次装载不会运行它」的原因
        // 说清（总闸关 / 还没信任）。判据与装载侧同源：总闸快照 = 调用方读好的
        // [dexLoaderEnabled]，信任 = [ModDexGate.isTrusted]，身份 = [ModCodeIdentity.read]。
        // 身份侧车刚由 ⑤‴ 写盘，损坏只可能是写后被外部改坏（照实报，不假设「刚写就一定好」）。
        val codeGateHint = if (codeArtifactPlan == null) {
            null
        } else {
            codeGateHintFor(rt2Dir, built.packageId, codeGateEnabled)
        }

        // 打满 100%：正常路径此时已到 99.6%+，这一发只兜住权重四舍五入的尾巴。
        progress.complete()
        return ModImportOutcome.Imported(
            ImportedPatchDetail(
                patchFileName = names.erbm,
                functionCount = built.report.functionCount,
                overrideCount = built.report.overrideCount,
                instructionCount = built.report.instructionCount,
                entryFunction = built.report.entryFunction,
                sourceFileNames = deduped.map { it.displayName },
                parseWarnings = built.report.parseWarnings + dedupWarnings + archiveWarnings + prepared.packMetaWarnings +
                    listOfNotNull(prepared.engineApiWarning) + assetWarnings + mediaWarnings + migrationWarnings,
                modRuntimeOffHint = if (modRuntimeEnabled) null else copy.modRuntimeOffHint,
                resourceEntryCount = resourceEntryCount,
                resourceWarnings = assetWarnings.toList(),
                versionChange = versionChange,
                packMetaWarnings = prepared.packMetaWarnings,
                engineApiWarning = prepared.engineApiWarning,
                charaTemplateEntryCount = charaTemplateEntryCount,
                codeGateHint = codeGateHint,
                engineTooOld = prepared.engineTooOld,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 批量导入（task-178：逐包顺序导入、坏包隔离、逐项结果）
    // ------------------------------------------------------------------

    /**
     * 批量导入：把一次多选拆成批次项后**逐项顺序**跑既有单包链 [import]。
     *
     * 复用口径（不复制单包逻辑）：批量层只做「分组 + 循环 + 收结果」，编译 / 转码 / 落盘 /
     * 身份校验 / 迁移仍只有 [import] 一份实现——每项调用即一次完整单包事务，失败已在该
     * 调用内折成 [ModImportOutcome.Failed] 并独立回滚，天然满足「好包照装、坏包只坏自己」。
     * 不再往本类里抽第二个单包函数体：既有 [import] 的复杂度已被 detekt 按签名冻结在
     * baseline（LongMethod / CyclomaticComplexMethod 等），抽壳会引入未冻结的新 ID——
     * 壳随小刀顺手抽、闸门不许跟着放宽。
     *
     * 分组与循环在 [ModImportBatchRunner]（单独成文件：分组 / 循环 / 收结果与单包链无关，
     * 留在本类会把类体撑过 detekt 的类体上限，而本类的既有复杂度已按签名冻结在 baseline，
     * 闸门不许跟着放宽）。分组口径：每个 zip 整包各成一项；非 zip 的直选源合成一项（保持
     * 「多选散装源 = 一个口上包」的既有语义）；项序 = 选中序（散装组落在首个散装文件的
     * 位置），UI 逐行照此序上屏。
     *
     * 失败隔离两道（[ModImportBatchRunner.run]）：单项异常 → 该项记 UNEXPECTED、后续项继续；
     * 循环本身异常 → 已完成项原样保留，失败原因进 [ModImportBatchOutcome.batchFailure]。
     */
    fun importBatch(
        files: List<PickedModFile>,
        copy: ModImportCopy = ModImportCopy.ZH,
        modRuntimeEnabled: Boolean = true,
        legacyMigrationEnabled: Boolean = true,
        declaredOverrides: List<String>? = null,
        /** 加密 zip 的解压密码（逐项同一份；null = 没密码，见 [import] 的同名参数）。 */
        password: String? = null,
    ): ModImportBatchOutcome {
        if (files.isEmpty()) {
            return ModImportBatchOutcome(
                items = emptyList(),
                batchFailure = ModImportOutcome.Failed(ModImportFailureKind.STORAGE, copy.noFilesPicked),
            )
        }
        // D2：一批共用一个共享编译上下文（base + 符号表 + 换名字典）。戳由现盘产物/数据面
        // 算定（[ModBatchCompileCache.stampOf]），只在未命中时真读——单包导入路径不受影响。
        // 已经带了一份共享上下文（测试注入 / 调用方复用）就用它，否则本批现建一份。
        val batchCompile = sharedCompile ?: ModBatchCompileCache()
        return ModImportBatchRunner.run(
            groups = ModImportBatchRunner.groupsOf(files),
            copy = copy,
            importOne = { group ->
                // B1：本项用一个**子令牌**（父 = 本次批导入的令牌）。封印只对「这一项」生效，
                // 所以第 1 项过了写盘边界之后，第 2..N 项仍然可取消；玩家在第 1 项写盘后按的
                // 取消也会广播给后续项（子令牌的 isRequested 读父），语义正好是
                // 「已装的不回退、剩下的停下」。没有令牌 ⇒ 仍是 null（零开销）。
                val scope = cancellation?.let { ModImportCancellation(parent = it) }
                controllerWithCancellation(scope, batchCompile)
                    .import(group, copy, modRuntimeEnabled, legacyMigrationEnabled, declaredOverrides, password)
            },
            unexpected = { unexpectedFailure(copy, it) },
            onItemStarted = onBatchItem,
        )
    }

    /** 未预期异常的统一折法：文案走既有 [ModImportCopy.unexpectedFormat]（不新增玩家可见字面量）。 */
    private fun unexpectedFailure(copy: ModImportCopy, e: Exception): ModImportOutcome.Failed =
        failed(
            ModImportFailureKind.UNEXPECTED,
            copy.fill(copy.unexpectedFormat, e.javaClass.simpleName, failureDetailText(e)),
            e,
        )

    /**
     * 「同一条导入链、另一枚取消令牌」的视图（批导入逐项用子令牌，见 [importBatch]）。
     *
     * 控制器本身无状态（[modStore] / [baseSource] / [gameRoot] + 两个调用方快照），换令牌只是
     * 换一个持有面：不复制任何实现、不新建第二份编译/落盘链。随用随建与宿主
     * （SettingsActivity.modImportController）同一条口径。
     */
    private fun controllerWithCancellation(
        token: ModImportCancellation?,
        compileCache: ModBatchCompileCache? = null,
    ): ModImportController =
        ModImportController(
            modStore = modStore,
            baseSource = baseSource,
            gameRoot = gameRoot,
            codeGateEnabled = codeGateEnabled,
            onProgress = onProgress,
            cancellation = token,
            onBatchItem = onBatchItem,
            sharedCompile = compileCache,
        )


    // 覆盖侧车派生（ERA-A3 二期 A；pack.json overrides → <pkg>.assetmap）
    // ------------------------------------------------------------------

    /**
     * 从 `archiveZips` 里取第一份 pack.json 条目字节（与 [packMetaOf] 同源：第一个带该条目的包胜）。
     * 缺条目返回 null ⇒ [deriveAssetMapBytes] 派生出空表侧车（重导时覆盖旧的，fail-closed）。
     */
    private fun firstPackJson(archiveZips: List<ByteArray>): ByteArray? =
        archiveZips.firstNotNullOfOrNull {
            ModZip.fixedEntryBytes(it, PACK_META_ENTRY_NAME, PACK_META_MAX_ENTRY_BYTES)
        }

    /**
     *  pack.json → `<packageId>.assetmap` 侧车字节（导入派生段的唯一出口，主链与纯资源包链共用）。
     *
     * fail-closed：
     * - 坏 `overrides` 声明由 [EraA3AssetMapWriter.parse] 逐项丢弃，只把合法项编码进侧车；
     *   未采信项以取证行并入 [warnings]（作者侧诊断，不上玩家 UI 文案表，故不触发三语闸），
     *   不静默吞错；
     * - 无 overrides / 全坏 ⇒ 编码出**0 条目**空侧车：重导时用空表覆盖旧侧车，
     *   消费面聚合到空映射 ⇒ 维持既有官方资源行为（不留上次安装的陈旧覆盖）。
     * - 本函数纯计算、不读盘不写盘、不抛：任何派生失败都收敛成空表，绝不因作者声明坏档
     *   把一份合法资源包拒之门外。
     */
    private fun deriveAssetMapBytes(
        packJson: ByteArray?,
        packageId: String,
        warnings: MutableList<String>,
    ): ByteArray {
        val parsed = EraA3AssetMapWriter.parse(packJson)
        for (rejected in parsed.rejected) warnings += "覆盖声明未采信：$rejected"
        return EraA3AssetMapWriter.encode(packageId, parsed.entries).toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------
    // 纯资源包载体导入（MODDX3-A3 一期；manifest-only，无 .erbm）
    // ------------------------------------------------------------------

    /**
     * 无 `.ERB`/`.ERH` 源的空解包 zip 的处置口（[import] ⓪ 分流）：逐个尝试按纯资源包载体导入，
     * 认下**第一个可信候选**；一个都不认 ⇒ 维持既有失败面（[emptyUnpackFailure]），fail-closed。
     *
     * 判据三件缺一不可（[importPureAssetPack] 内逐件校验）：
     * 1. 可信 `eratw-pack.json`（[parsePackMeta]：schema=1 + packageId 自述合法；
     *    version 缺失/非法也只回落 "1"，不因元数据坏档阻挡资源包身份——与口上源链同口径）；
     * 2. ≥1 条**可收下**的 `<自述名>.assets/` 资源（合法名 + 限额内；全被跳过/超限 ⇒ 拒）；
     * 3. zip 内 0 条 `.ERB`/`.ERH`（[ModZip.unpack] 已空，本函数的调用前提）。
     *
     * 多候选只认第一个：混合选择里哪份资源是「本包」无法判定，静默合并会重演资源面同名冲突，
     * 取先 + 告知玩家（告警走既有资源面通道）比猜更稳。
     */
    private fun importWithoutSources(
        emptyZips: List<PickedModFile>,
        archiveZips: List<ByteArray>,
        copy: ModImportCopy,
        modRuntimeEnabled: Boolean,
    ): ModImportOutcome {
        for (zip in emptyZips) {
            val declared = parsePackMeta(
                ModZip.fixedEntryBytes(zip.bytes, PACK_META_ENTRY_NAME, PACK_META_MAX_ENTRY_BYTES),
            )
            // 可信身份 = schema 认得 + 自述包名合法。version 坏档只回落 "1"（parsePackMeta 已处理），
            // 不阻挡；但 schema 不认识 / 自述包名非法（ignored NON-null 的对应因）一律不当载体。
            if (!isTrustedCarrierMeta(declared)) continue
            when (val result = importPureAssetPack(zip, declared, archiveZips, copy, modRuntimeEnabled)) {
                is ModImportOutcome.Imported -> return result
                // 该候选资源不合规（全被跳过 / 超限 / 冲突）⇒ 不回退到下一个候选，直接维持失败面：
                // 「认下但资源坏」与「没认下」都指向同一份失败文案，fail-closed 不静默换候选。
                is ModImportOutcome.Failed -> return result
                // 取消：纯资源包链内部不经过相位边界（`importPureAssetPack` 不调 enter），本态
                // 在这里不可达；照实透传而不是折成失败——万一将来这条链接上取消，也不许把它
                // 写成「包有问题」。
                is ModImportOutcome.Cancelled -> return result
            }
        }
        val first = emptyZips.first()
        return emptyUnpackFailure(copy, first.displayName, first.bytes)
    }

    /**
     * 判断包元数据是否可信到足以当纯资源包载体身份：schema=1（[parsePackMeta] 已保证）+
     * 自述包名合法（市场包 id 正则已校验，存在 packageId 即合法）。
     *
     * 注意不要求 version 可信：[parsePackMeta] 对 version 坏档返回 ignored=VERSION 但 packageId
     * 仍保留；纯资源包没有运行期函数，version 只是成功页读数，回落 "1" 不影响资源可见性。
     * 唯一排除的是 PACKAGE_ID_PREFIX 冲突（自述名与包内资源前缀自相矛盾）——那种元数据整体不可信。
     */
    private fun isTrustedCarrierMeta(meta: PackMeta): Boolean =
        meta.packageId != null && meta.ignored != PackMetaIgnore.PACKAGE_ID_PREFIX

    /**
     * 落盘一份纯资源包载体：manifest-only（无 `.erbm`），manifest 由包元数据派生为 RT2MANIFEST/4
     * （displayName = 自述包名触发 /4 段，零 ManifestCodec 改动）；packageId = [assetPackageIdFor]。
     *
     * 落盘最小件集（`mods/rt2/`）：
     * - `<packageId>.manifest`：声明事务仍由 ModRuntimeAssembly.attach 全量加载；链接期被
     *   ModChainAssembly 单向配对跳过（载体无 `.erbm`，只压「每 `.erbm` 必有 manifest」方向）。
     * - `<packageId>.sources`：**空名单** provenance = 载体形态标记。普通导入恒非空，崩溃残留
     *   不可能命中此形（写序 provenance 先于容器），孤儿 GC 据此识别载体、不误删（见 RECON §3）。
     * - `<packageId>.assets/`：资源目录，[ModImportAssets.stageSafely] 原子重挂；运行期
     *   ModResourceStore 按 packageId 读，资源注入随 attach 无条件发生。
     * 不落 `.erbm`（无代码可装）、不落 `.sources.sha256`（载体无源可重编，mtime 判据无意义）。
     *
     * fail-closed：资源全被跳过 / 超限整面拒绝 ⇒ [emptyUnpackFailure] 维持既有失败面；
     * 任一步落盘 / 读回失败 ⇒ 清理临时目录与已落盘件（零半套残留），折 STORAGE / IDENTITY。
     */
    private fun importPureAssetPack(
        carrier: PickedModFile,
        declared: PackMeta,
        archiveZips: List<ByteArray>,
        copy: ModImportCopy,
        modRuntimeEnabled: Boolean,
    ): ModImportOutcome {
        val selfName = declared.packageId!!
        val packageId = ModImportController.assetPackageIdFor(selfName)
        val rt2Dir = File(modStore.modsDir, ModRuntimeAssembly.RT2_MANIFEST_DIR_NAME)

        // ④′ 资源面：复用与口上源链完全相同的校验 + 原子落盘（限额 / 路径穿越 / 同名冲突同源）。
        val plan = try {
            ModImportAssets.stageSafely(archiveZips, packageId, rt2Dir, copy)
        } catch (e: ModImportAssets.AssetConflictException) {
            return failed(ModImportFailureKind.STORAGE, e.message ?: copy.unknownStorageError, e)
        }
        // ④″ 旁挂媒体资源面（ADR-014 S4）：载体包同样可声明 `resources`，口径与源链一致。
        val mediaPlan = try {
            ModImportMediaAssets.stageSafely(
                archiveZips,
                ModImportMediaAssets.MediaTarget(packageId, declared.resources, gameRoot, rt2Dir),
                copy,
            )
        } catch (e: ModImportMediaAssets.MediaDirConflictException) {
            plan.staged?.discard()
            return failed(ModImportFailureKind.STORAGE, e.message ?: copy.unknownStorageError, e)
        }
        // 无可收下资源（0 条 / 全跳过 / 整面超限）= 第三判据不成立 ⇒ fail-closed。
        if (plan.staged == null || plan.entryCount <= 0) {
            plan.staged?.discard()
            mediaPlan.staged?.discard()
            return emptyUnpackFailure(copy, carrier.displayName, carrier.bytes)
        }

        // ERA-A3 二期 A：pack.json overrides → 覆盖侧车字节（派生段纯计算，fail-closed 收敛成空表/合法表）。
        val carrierOverrideWarnings = ArrayList<String>()
        val assetMapBytes = deriveAssetMapBytes(
            ModZip.fixedEntryBytes(carrier.bytes, PACK_META_ENTRY_NAME, PACK_META_MAX_ENTRY_BYTES),
            packageId,
            carrierOverrideWarnings,
        )
        val assetMapName = packageId + ModDx3AssetMap.SIDECAR_EXTENSION

        // manifest 由 pack.json 派生：RT2MANIFEST/4（displayName 非空触发 /4 元数据段）。
        val descriptor = com.eratw.port.core.patch.ModuleDescriptor(
            packageId = packageId,
            version = declared.version,
            displayName = selfName,
        )
        val manifestBytes = try {
            ManifestCodec.encode(descriptor)
        } catch (e: Exception) {
            plan.staged?.discard()
            mediaPlan.staged?.discard()
            return failed(
                ModImportFailureKind.COMPILE,
                copy.fill(copy.artifactEncodeFailedFormat, failureDetailText(e)),
                e,
            )
        }

        // 落盘序：provenance（空名单，载体标记）→ manifest → 切换前校验 → 资源目录 swap。
        val sourcesBytes = ModPackageInventory.sourcesBytes(emptyList())
        // 写之前记「是否已有完整旧载体」：失败收尾据此区分「本次半成品」与「上一版可用载体」。
        val hadCarrier = File(rt2Dir, packageId + ModPackageInventory.MANIFEST_EXTENSION).isFile
        writeCarrierArtifacts(rt2Dir, packageId, manifestBytes, sourcesBytes, copy)?.let { failure ->
            plan.staged?.discard()
            mediaPlan.staged?.discard()
            deleteCarrierArtifacts(rt2Dir, packageId, hadCarrier)
            gcHalfBaked(rt2Dir, packageId)
            return failure
        }

        // 覆盖侧车落盘（附加面 best-effort，同主链 ⑤‴）：无声明写空表覆盖旧侧车，写失败只留 WARN。
        bestEffortWrite("覆盖侧车落盘失败，本次覆盖声明未生效：") {
            ModArtifactIo.saveArtifact(rt2Dir, assetMapName, assetMapBytes)
        }?.let { carrierOverrideWarnings += it }

        var resourceEntryCount = 0
        val commitWarnings = ArrayList<String>()
        val staged = plan.staged!!
        try {
            staged.commit(rt2Dir)
            resourceEntryCount = plan.entryCount
        } catch (e: Exception) {
            // 与主链 ⑤″ 同口径：资源 swap 失败只留 WARN、不回退载体成功（manifest + 空 sources
            // 已读回校验通过，载体身份在场）；仅资源面这一附加面未生效。
            staged.discard()
            commitWarnings += copy.fill(copy.resourceCommitFailedFormat, failureDetailText(e))
        }
        // 媒体资源面落盘（ADR-014 S4）：与 `.assets` 同口径，失败只留 WARN、不回退载体成功。
        commitMedia(mediaPlan, copy, commitWarnings)

        val metaWarnings = declared.packageIdPrefixWarning(copy)?.let { listOf(it) } ?: emptyList()
        // 两侧合并：HEAD 的载体覆盖 WARN（CARRIER-OVERRIDE 面）与 mediaimport 的媒体资源 WARN 都要上屏。
        val allWarnings = plan.warnings.toList() + mediaPlan.warnings + metaWarnings +
            commitWarnings + carrierOverrideWarnings
        return ModImportOutcome.Imported(
            ImportedPatchDetail(
                patchFileName = packageId + ModPackageInventory.MANIFEST_EXTENSION,
                functionCount = 0,
                instructionCount = 0,
                entryFunction = "",
                sourceFileNames = emptyList(),
                parseWarnings = allWarnings,
                modRuntimeOffHint = if (modRuntimeEnabled) null else copy.modRuntimeOffHint,
                resourceEntryCount = resourceEntryCount,
                resourceWarnings = plan.warnings.toList(),
                versionChange = versionChangeOf(installedManifestOf(rt2Dir, packageId)?.version, declared.version),
                packMetaWarnings = metaWarnings,
                assetPackOnly = true,
            ),
        )
    }

    /**
     * 载体件落盘（纯资源包专用）：provenance（空名单）+ manifest 一次事务提交，切换前在 staged
     * 文件上验真（manifest packageId 必须与派生身份一致；provenance 必须是空名单 = 载体形态标记）。
     * 失败返回已构造的失败面（事务已把旧件原样保留 / 新包删净，调用方只需回收暂存面）。
     */
    private fun writeCarrierArtifacts(
        rt2Dir: File,
        packageId: String,
        manifestBytes: ByteArray,
        sourcesBytes: ByteArray,
        copy: ModImportCopy,
    ): ModImportOutcome? {
        val sourcesName = packageId + ModPackageInventory.SOURCES_EXTENSION
        val manifestName = packageId + ModPackageInventory.MANIFEST_EXTENSION
        val failure = runCatching {
            ModArtifactTransaction.commit(
                rt2Dir,
                listOf(
                    ArtifactPiece(sourcesName, sourcesBytes),
                    ArtifactPiece(manifestName, manifestBytes),
                ),
                validate = { staged ->
                    val byName = staged.associateBy { it.name }
                    val descriptor = ManifestCodec.decode(byName.getValue(manifestName).bytes)
                    check(descriptor.packageId == packageId) {
                        "manifest packageId 不符：期望 $packageId，实为 ${descriptor.packageId}"
                    }
                    check(byName.getValue(sourcesName).bytes.contentEquals(sourcesBytes)) {
                        "载体 provenance 必须是空名单（载体形态判据）"
                    }
                },
            )
        }.exceptionOrNull() ?: return null
        val identityHeld = failure is ModArtifactTransaction.ValidationFailed
        val format = if (identityHeld) copy.verifyWrittenFailedFormat else copy.artifactSaveFailedFormat
        val kind = if (identityHeld) ModImportFailureKind.IDENTITY else ModImportFailureKind.STORAGE
        return failed(kind, copy.fill(format, failureDetailText(failure)), failure)
    }

    /**
     * 落盘段失败收尾的轻量 GC：只对本次这个包重跑孤儿判据（[ModPackageInventory.gcHalfBaked]），
     * 清掉历史崩溃留下的同 id 半成品；完整包（含上一版可用产物）一律保留。
     *
     * 事务已保证本轮写入要么全落要么回滚，这条钩子是第二道保险；全程吞异常，不改导入失败面。
     */
    internal fun gcHalfBaked(rt2Dir: File, packageId: String) {
        runCatching { ModPackageInventory.gcHalfBaked(packageId, rt2Dir, modStore.modsDir) }
    }

    /**
     * 载体失败收尾：本轮写入由事务回滚，这里只兜历史崩溃残留（[ModPackageCleaner.CARRIER_RESIDUE]：
     * provenance / 指纹 / manifest / 覆盖侧车 / 代码身份侧车 / 资源树 / 模板树）。
     *
     * [hadCarrier] = 本次导入**之前**已存在完整旧载体（`<pkg>.manifest` 在场）时跳过：那是上一版
     * 可用载体，事务已原样保留，删了就是把可用包打残（旧实现无此判据，会把同 id 旧载体一起删）。
     */
    private fun deleteCarrierArtifacts(rt2Dir: File, packageId: String, hadCarrier: Boolean) {
        if (hadCarrier) return
        ModPackageCleaner.clean(
            rt2Dir,
            CleanRequest(
                packageId = packageId,
                members = ModPackageCleaner.CARRIER_RESIDUE,
                reason = "载体导入失败收尾",
            ),
        )
    }

    /**
     * 纯资源包之外的空解包 zip 维持**既有失败面**（与改造前逐字相同）：
     * 素材包（[ModZip.looksLikeAssetPack]）指路素材导入卡；否则 zipNoEntriesFormat。
     * 本函数是放宽闸的「反向证明」锚：若把 [importWithoutSources] 的载体分支去掉，
     * 所有空解包 zip 都落这里 ⇒ 纯资源包被旧文案拒绝。
     */
    private fun emptyUnpackFailure(copy: ModImportCopy, zipName: String, bytes: ByteArray): ModImportOutcome.Failed =
        if (ModZipAssetProbe.looksLikeAssetPack(bytes)) {
            ModImportOutcome.Failed(
                ModImportFailureKind.STORAGE,
                copy.fill(copy.zipLooksLikeAssetPackFormat, zipName),
            )
        } else {
            ModImportOutcome.Failed(
                ModImportFailureKind.STORAGE,
                copy.fill(copy.zipNoEntriesFormat, zipName),
            )
        }

    companion object {
        /** packageId 十六进制小写表（与 SHA-256 摘要前 4 字节同源；供 ModImportOutcomes 的扩展共用）。 */
        internal const val PACKAGE_ID_HEX: String = "0123456789abcdef"

        /** packageId 取摘要前几字节（裁定 3：8 位十六进制 = 4 字节）。 */
        internal const val PACKAGE_ID_BYTES: Int = 4

        /** 每字节两位十六进制字符。 */
        internal const val HEX_CHARS_PER_BYTE: Int = 2

        /** 单字节取数值的掩码。 */
        internal const val BYTE_MASK: Int = 0xFF

        /** 低半字节掩码（`v and 0x0F`）。 */
        internal const val NIBBLE_MASK: Int = 0x0F

        /** 高半字节右移位数。 */
        internal const val NIBBLE_BITS: Int = 4


        /**
         * 设备端并集产物的固定文件名（mods 根，[ModPatchLoader.PATCH_EXTENSION] 口径）。
         *
         * 存在理由：补丁窗口恒锚定裸 base 产物（I3），装载器按文件名序逐张叠加时，第二张
         * 同样锚裸 base 的窗口必撞 [com.eratw.port.core.code.ProgramOverlay] 的窗口对齐闸
         * ——多张设备端补丁**结构性不能并存**。所以导入链的产物只此一张：mods 里全部
         * 留档 .ERB + 本次新源一次性并集重编（= 原版 PC「全部口上一起装载」的设备端等价形）。
         */
        const val UNION_PATCH_NAME: String = "kojo-imports" + ModPatchLoader.PATCH_EXTENSION

        /**
         * 纯资源包载体的包身份派生（MODDX3-A3）：`kojo-` 前缀 + sha256(作者自述包名) 前 8 位十六进制。
         *
         * 与 [ModImportController.packageIdFor] 同构（同前缀、同摘要前 4 字节、同 hex 表），只是
         * 输入语义不同：口上源包用「留档源名集合」，载体无源，用 pack.json 自述包名（[PackMeta.packageId]）。
         * 借用 kojo- 前缀 = 列表呈现 IMPORTED（[ModManageModel] 三态来源判据只看前缀）、有卸载按钮
         * 且资源面命名空间与普通包一致（ModResourceStore 按 packageId 读 `<pkg>.assets/`）。
         * 同一自述包名的载体重导 = 同 packageId = 原地替换（与口上源包「包级替换」同口径）。
         */
        internal fun assetPackageIdFor(declaredPackageId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(declaredPackageId.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(PACKAGE_ID_BYTES * HEX_CHARS_PER_BYTE)
            for (i in 0 until PACKAGE_ID_BYTES) {
                val v = digest[i].toInt() and BYTE_MASK
                hex.append(PACKAGE_ID_HEX[v ushr NIBBLE_BITS]).append(PACKAGE_ID_HEX[v and NIBBLE_MASK])
            }
            return ModPackageInventory.PACKAGE_ID_PREFIX + hex.toString()
        }
    }
}

/** 随包模板落盘子目录后缀：`mods/rt2/<packageId>.chara/`（ERA-A2 收录面）。 */
private const val CHARA_TEMPLATE_DIR_SUFFIX = ".chara"
