package com.eratw.port.android

import com.eratw.port.core.mod.ErbModuleContainer
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.modapi.ModApi
import com.eratw.port.platform.storage.ModStore

// 导入域的数据形状与纯函数格式面（原 ModImportController.kt 顶部 + 尾部模型）。

/**
 * 一份 SAF 选中的口上源文件（R7-C5 导入链的输入）。
 * 两种形态（D3，2026-11-29）：
 * - **内存形态**：字节随对象一起进来（zip 条目展开、市场成品包、单测合成的 booster 源）；
 * - **落盘形态**：SAF 选中的整包先由 [ModImportSpool] 流式写到 `cacheDir/modimport-spool/`，
 *   对象只持文件路径。10 个 4 MiB 的包在内存形态下常驻 40 MiB，落盘形态常驻 0（实测见
 *   `ModImportSpooledSourceTest`）。上限仍在读取口：`ModStore.MAX_MOD_BYTES`。
 *
 * zip 整包也以本形态进链：[ModImportController.import] 里按扩展名展开成条目源
 * （[ModZip.unpack]），[displayName] 随之换成 zip 内条目的相对路径。
 */
class PickedModFile private constructor(
    /** SAF 的 DISPLAY_NAME（导入链用它过 [ModStore] 的文件名校验与排序）。 */
    val displayName: String,
    /** 内存形态的字节（zip 条目、单测、市场桥的成品包）。落盘形态恒 null。 */
    private val memory: ByteArray?,
    /** 落盘形态的字节来源（SAF 直选文件，D3）。内存形态恒 null。 */
    private val spooled: java.io.File?,
    /** 是否来自 zip 整包展开（[ModImportController.import] 内部置位；直选文件恒 false）。 */
    val fromArchive: Boolean,
) {

    /** 内存形态（既有调用点与单测、zip 条目、市场壳都用这条）。 */
    constructor(displayName: String, bytes: ByteArray, fromArchive: Boolean = false) :
        this(displayName, bytes, null, fromArchive)

    /**
     * 落盘形态（D3）：SAF 选中的整包先流式落到临时文件，这里只留文件句柄（不持字节）。
     *
     * 峰值依据：10 个 4 MiB 的包在内存形态下常驻 40 MiB（[residentBytes] 实测），落盘形态
     * 常驻 0——每个字节只在用到的那一刻现读（[bytes] 是 getter，不是缓存的字段）。
     */
    constructor(displayName: String, spooled: java.io.File, fromArchive: Boolean = false) :
        this(displayName, null, spooled, fromArchive)

    /**
     * 文件字节。落盘形态**每次现读**（不缓存）：这正是 D3 降峰值的手段——缓存回字段就
     * 等于把 10 个包的全套字节又钉回堆上。调用方都是「读一次、用完即走」的形态（解包、
     * 解码、写留档），重复现读的代价换的是常驻峰值的下降。
     */
    val bytes: ByteArray
        get() = memory ?: requireNotNull(spooled) { "PickedModFile 既无内存字节也无落盘来源" }.readBytes()

    /** 这份源的大小（字节）；落盘形态读文件长度，不碰内容。 */
    val byteCount: Long
        get() = memory?.size?.toLong() ?: spooled?.length() ?: 0L

    /** 常驻堆的字节数：内存形态 = 元件数，落盘形态恒 0（D3 判据直接量这个）。 */
    val residentBytes: Int
        get() = memory?.size ?: 0

    /** 落盘形态的来源文件（清理临时文件用；内存形态 null）。 */
    internal val spoolFile: java.io.File?
        get() = spooled

    private var memoryText: String? = null

    /**
     * 源文本：走 [ModSourceCodec]——严格 UTF-8 试解、解不动回落 CP932（社区口上文件几乎
     * 全是 Shift-JIS 编码，无条件 UTF-8 会整份乱码）。
     *
     * 内存形态解一次就记住（同一份字节反复解码没有意义）；**落盘形态不缓存**——缓存解码
     * 结果等于把整包文本钉回堆上，D3 的峰值收益就没了。
     */
    val text: String
        get() {
            val mem = memory
            if (mem != null) {
                memoryText?.let { return it }
                return ModSourceCodec.decode(mem).also { memoryText = it }
            }
            return ModSourceCodec.decode(bytes)
        }

    /**
     * 落盘留档名：zip 条目把相对路径切出主名（`sub/foo.ERB` → `foo.ERB`，`/` 与 `\`
     * 双支持——个别 Windows 打包器用反斜杠写条目路径），直选文件名无分隔符原样返回。
     * [ModStore] 的文件名合同禁分隔符，路径串只能活到这一步；切主名顺带消解 zip 条目
     * 名里的 `../` 穿越（穿越段在最后一个分隔符之前）。直选文件不切：SAF 的
     * DISPLAY_NAME 理论上不含分隔符，真出现就该让 [ModStore.validateName] 的防呆闸
     * 报红，而不是静默把 `bad/name.ERB` 改名成 `name.ERB`。
     */
    internal val diskName: String
        get() = if (fromArchive) displayName.substringAfterLast('/').substringAfterLast('\\') else displayName
}

/** 导入失败的类别（UI 报错页按它选标题；[UNEXPECTED] 是三态之外的内部兜底，禁静默）。 */
enum class ModImportFailureKind {
    /** 编译期拒绝（I6 四闸 / 解析失败 / 词法错误）。 */
    COMPILE,

    /** 补丁与 base 身份不符（I3；含落盘读回的头字段比对失败）。 */
    IDENTITY,

    /** 存储面失败（ModStore 拒收 / 目录建不出 / 落盘失败 / SAF 读取失败）。 */
    STORAGE,

    /**
     * 加密 zip 需要解压密码（或密码不对）。
     *
     * 单列一类的理由：这是**玩家可修复**的失败（输入密码即可），与「包坏了 / 盘满了」
     * 不同处置；壳层据此弹密码框重试，而不是只把一句报错丢给玩家。
     */
    PASSWORD,

    /**
     * 选中的是 RAR / 7z / tar.gz 这类**纯 JVM 解不开**的容器（[ModArchiveFormats]）。
     *
     * 与 [PASSWORD] 同属「玩家可修复」，但修法不同：那条是输密码，这条是先解压 / 重打成
     * zip。混进 [STORAGE] 会让玩家去查剩余空间，方向就错了。
     */
    ARCHIVE,

    /**
     * 前置包缺失 / 依赖声明无法解析（C2）：导入在落盘前拒绝，玩家先装前置再重导。
     *
     * 与 [COMPILE] 分开：包本身没毛病，缺的是**另一个包**——玩家该做的动作是去装前置，
     * 不是去改源。混进编译失败面会让玩家拿着报错找作者，方向就错了。
     */
    DEPENDENCY,

    /** 未预期异常（防御兜底；文案带异常类名，绝不静默吞）。 */
    UNEXPECTED,
}

/** 导入成功详情（UI 成功态与测试断言面）。 */
data class ImportedPatchDetail(
    /** 落盘的模块容器文件名（`mods/rt2/<packageId>.erbm`）。 */
    val patchFileName: String,
    /** 补丁新增函数数。 */
    val functionCount: Int,
    /** 补丁段新增指令数（绝对口径 − base）。 */
    val instructionCount: Int,
    /** 补丁入口函数名（补丁头 `entry-function` 字段，大写归一）。 */
    val entryFunction: String,
    /** 本次导入保存的源文件名（mods 里的 `.ERB`/`.ERH`；zip 条目如实列出 zip 内相对路径，按文件名序）。 */
    val sourceFileNames: List<String>,
    /** 编译期非致命告警（C1 的 level 1 语义；不影响成败）。 */
    val parseWarnings: List<String>,
    /**
     * Mod 运行总闸未开时的状态说明（M2-4 裁定 7）：非 null 时成功页追加一行，
     * 说明「导入内容要开启总闸后、重开一局才生效」。
     */
    val modRuntimeOffHint: String? = null,
    /**
     * 本包里被声明为**覆盖**游戏原函数的函数数（R7-①；放在字段表末尾，位置式构造的
     * 既有调用点与用例逐位不变）。
     *
     * 与 [functionCount] 不是相加关系：覆盖函数同时也在补丁新增函数里（它们是模块自己的
     * 载荷），本数只是其中「与游戏原函数同名、按覆盖装载」的那一部分。原版对形态一致的
     * 口上就是「后装载者胜出」，这里把它显式报给玩家，不留静默遮蔽。
     */
    val overrideCount: Int = 0,
    /**
     * 本次导入落盘的**资源条目数**（Lane BH：导入包携带 `"<packageId>.assets/"` 资源）。
     *
     * 0 = 本次没有资源面：普通口上包、条目全部被跳过、限额整面拒绝、或资源落盘失败。
     * 跳过/拒绝/失败原因见 [resourceWarnings]（玩家可见文案，同时也合并进 [parseWarnings] 上屏），不静默。
     */
    val resourceEntryCount: Int = 0,
    /**
     * 本次导入的资源面告警（**玩家可见文案**，已按本次 [ModImportCopy] 语言档拼好）。
     *
     * 与 [parseWarnings] 的关系：本列表也会原样合并进 [parseWarnings]（成功页靠它逐行展示），
     * 单列出来是给测试与后续 UI 单独取用，不必靠 `[mod.resources]` 字符串前缀反解析——该取证
     * 前缀已从玩家面移除。
     */
    val resourceWarnings: List<String> = emptyList(),
    /**
     * 本次导入相对盘上同包旧产物的版本关系（BU：新增 / 重装 / 版本变化；放字段表末尾，
     * 位置式构造的既有调用点与用例逐位不变）。
     *
     * 判据在 [versionChangeOf]（导入前读旧 `mods/rt2/<packageId>.manifest` 的 version）。
     * 只做字符串相等比较：降级与升级同形，原样显示「旧 → 新」不拦。成功页取用点 =
     * [ImportedPatchDetail.versionChangeSummaryLine]（首次安装整行不出）。
     */
    val versionChange: ImportVersionChange = ImportVersionChange.FirstInstall,
    /**
     * 包级元数据的玩家可见告警（CH）：目前唯一来源 = 自述包名与包内资源目录前缀自相矛盾
     * （`PackMetaIgnore.PACKAGE_ID_PREFIX`），已按本次 [ModImportCopy] 语言档拼好。
     *
     * 与 [resourceWarnings] 同口径：本列表也会原样合并进 [parseWarnings]（成功页靠它逐行展示），
     * 单列出来是给测试与后续 UI 单独取用。其余未采信原因（缺失 / 坏档 / schema 不认识 / 版本
     * 形态非法）是作者侧打包问题、玩家无可行动，不进本表（保持静默）。放字段表末尾，位置式
     * 构造的既有调用点与用例逐位不变。
     */
    val packMetaWarnings: List<String> = emptyList(),
    /**
     * 引擎 API 下限告警（DC）：本包元数据声明的 min-api 高于本机 `ModApi.VERSION` 时非空，
     * 已按本次 [ModImportCopy] 语言档拼好（判据 = [engineApiGateWarning]）。
     *
     * 与 [resourceWarnings] / [packMetaWarnings] 同口径：本值也会原样合并进 [parseWarnings]
     * （成功页靠它逐行展示），单列出来是给测试与后续 UI 单独取用。**不改导入成败**：本包照常
     * 落盘并写进产物 manifest 的 `/6` min-api 段，真正的拒载在装配期（`ModChainAssembly`
     * 整链 fail-closed）。min-api 为 0 / 低于或等于当前引擎 / 元数据未采信时恒为 null。
     * 放字段表末尾，位置式构造的既有调用点与用例逐位不变。
     */
    val engineApiWarning: String? = null,
    /**
     * 本次导入是否为**纯资源包**（MODDX3-A3 一期：manifest-only 载体形态，无 `.erbm`）。
     *
     * true 时成功页改用 [ModImportCopy.assetPackSucceededDetailFormat]（函数数 / 指令数 /
     * 入口函数三个槽位对纯资源包没有语义），「源文件已保存」行整行不出（没有留档源）。
     * 放字段表末尾，位置式构造的既有调用点与用例逐位不变。
     */
    val assetPackOnly: Boolean = false,
    /**
     * 本次导入随包落盘的**角色模板条目数**（ERA-A2 收录面：`Chara*.csv` →
     * `mods/rt2/<packageId>.chara/`）。0 = 本次没有随包模板；数量只做测试与诊断取证，
     * 不进成功页文案（不新增玩家可见字面量，故不动三语文案表/形状闸）。
     */
    val charaTemplateEntryCount: Int = 0,
    /**
     * 本次导入带了代码产物、且**下次装载不会运行它**时的代码闸提示（task-179）。
     *
     * null = 普通口上包（没有代码产物）或代码现在就会生效；非 null 时成功页追加一行，
     * 说明「为什么装了却没生效」以及该去哪里处理（判据在 [modCodeGateHint]，句式在
     * [ModImportCopy.modCodeGateHintFormat]）。放字段表末尾，位置式构造的既有调用点与用例
     * 逐位不变。
     */
    val codeGateHint: ModCodeGateHint? = null,
    /**
     * 本包编译期要求的引擎面高于本机时的版本缺口读数（本 lane）：非 null 时成功页追加一行 amber，
     * 说明「这个包要求什么版本、本机是什么版本、本机不会装载它」。
     *
     * 判据不在这里重算：填值点 = [PackMeta.engineSurfaceGap]，它直接问装载期唯一 ABI 闸
     * [ModDexGate.verdict]（`compiledSurface > ModApi.VERSION` ⇒ 拒），本值只是把结论折成两个
     * 版本号；**不改导入成败**（包照常落盘，装载期照旧拒载）。取用点 =
     * [ImportedPatchDetail.engineTooOldLine]。放字段表末尾，位置式构造的既有调用点与用例逐位不变。
     */
    val engineTooOld: EngineSurfaceGap? = null,
    /**
     * 本次导入是否为**成品包**（ERAFIN-C3：zip 自带编译产物两件套 `<pkg>.manifest` +
     * `<pkg>.erbm`，跳过编译链直接落盘，见 [ModFinC3PackagedImport]）。
     *
     * true 时成功页改用 [ModImportCopy.packagedSucceededDetailFormat]（成品包没有「入口
     * 函数」读数，[succeededDetailFormat] 的入口槽对它没有语义），且「源文件已保存」整行
     * 不出（成品包没有留档源）。与 [assetPackOnly] 互斥（纯资源包无 `.erbm`，成品包必有）。
     * 放字段表末尾，位置式构造的既有调用点与用例逐位不变。
     */
    val packagedModuleOnly: Boolean = false,
    /**
     * 本次导入是否为**纯 DEX 代码包**（Wave 3C：zip 根级 `code.mod` + `<pkg>.manifest`，无 ERB 源、
     * 无 `.erbm`，见 [ModDexPackImport]）。
     *
     * true 时成功页改用 [ModImportCopy.codePackSucceededDetailFormat]：纯 DEX 包没有函数 / 指令 /
     * 入口三个读数（那是补丁的读数，代码包是整模块本体）。与 [assetPackOnly]、[packagedModuleOnly]
     * 三者互斥：纯资源包无代码，成品包必有 `.erbm`，本形态只有 `code.mod`。
     * 「源文件已保存」整行同样不出（代码包没有留档源）。放字段表末尾，位置式构造的既有调用点与
     * 用例逐位不变。
     */
    val codePackOnly: Boolean = false,
)

/**
 * 成功页的「资源 N 条」行（Lane BH，`resourceSummaryFormat` 的唯一取用点）。
 *
 * `resourceEntryCount <= 0` ⇒ 返回 null = **整行不显示**：普通口上包没有资源面，加一行
 * 「资源 0 条」纯属噪声。拆分纯函数是为了让「0 条不出行 / N 条带读数」进 JVM 单测
 * （Compose 里的 if 本身测不到）；上屏点 = `ModImportUi.SuccessBlock`。
 */
internal fun ImportedPatchDetail.resourceSummaryLine(copy: ModImportCopy): String? =
    if (resourceEntryCount > 0) copy.fill(copy.resourceSummaryFormat, resourceEntryCount) else null

/**
 * 成功页的详情行（MODDX3-A3：按包形态选模板；ERAFIN-C3 加成品包形态）。
 *
 * 纯资源包（[ImportedPatchDetail.assetPackOnly]）没有函数 / 指令 / 入口三个读数，
 * 既有 [ModImportCopy.succeededDetailFormat] 的槽位对它全是噪声；改用
 * [ModImportCopy.assetPackSucceededDetailFormat]（manifest 名 + 资源条数）。
 * 成品包（[ImportedPatchDetail.packagedModuleOnly]）有函数/指令读数但没有「入口函数」
 * （入口是补丁的定位信息，成品包是零基线模块本体，见 [ModFinC3PackagedImport]）；
 * 改用 [ModImportCopy.packagedSucceededDetailFormat]（容器名 + 函数数 + 指令数）。
 * 纯 DEX 代码包（[ImportedPatchDetail.codePackOnly]，Wave 3C）连函数/指令读数也没有（整模块本体，
 * 读数要等装载期），改用 [ModImportCopy.codePackSucceededDetailFormat]（代码产物文件名）。
 * 拆纯函数与 [resourceSummaryLine] 同款理由：Compose 里的分支测不到，上屏点 =
 * `ModImportUi.SuccessBlock`。
 */
internal fun ImportedPatchDetail.successDetailText(copy: ModImportCopy): String =
    when {
        assetPackOnly -> copy.fill(copy.assetPackSucceededDetailFormat, patchFileName, resourceEntryCount)
        packagedModuleOnly -> copy.fill(
            copy.packagedSucceededDetailFormat,
            patchFileName,
            functionCount,
            instructionCount,
        )
        codePackOnly -> copy.fill(copy.codePackSucceededDetailFormat, patchFileName)
        else -> copy.fill(
            copy.succeededDetailFormat,
            patchFileName,
            functionCount,
            instructionCount,
            entryFunction,
        )
    }

/**
 * 成功页的「本包要求更新引擎」提示行（本 lane）：非 null 时上屏一行 amber。
 *
 * 判据 = [ImportedPatchDetail.engineTooOld] 非 null（与 [ModDexGate.verdict] 同口径：包编译期面
 * 高于本机 `ModApi.VERSION` ⇒ 装载期整包拒载）。拆纯函数与 [resourceSummaryLine] 同款理由：
 * Compose 里的分支测不到，上屏点 = `ModImportUi.SuccessBlock`。
 */
internal fun ImportedPatchDetail.engineTooOldLine(copy: ModImportCopy): String? =
    engineTooOld?.let { gap ->
        copy.fill(copy.engineTooOldWarningFormat, gap.required, gap.current)
    }

/**
 * 包元数据 → ABI 版本缺口读数（本 lane 的导入面投影）。
 *
 * **判据不在这里**：直接问装载期唯一 ABI 闸 [ModDexGate.verdict]，只把「被判拒」折成玩家可读的
 * 两个版本号（[EngineSurfaceGap.required] = 包要求、[EngineSurfaceGap.current] = 本机引擎）；
 * 未声明 / 不高于本机 ⇒ null。因此本函数与装载期判定不可能分叉：`verdict` 放行就一定 null，
 * 判拒就一定两个数齐全。
 *
 * @param engineApi 本机引擎的 mod-api 版本（缺省 [ModApi.VERSION] = 本 APK 编译进的内核面）
 */
internal fun PackMeta.engineSurfaceGap(engineApi: Int = ModApi.VERSION): EngineSurfaceGap? =
    if (ModDexGate.verdict(this, engineApi).isAllowed) {
        null
    } else {
        compiledSurface?.let { EngineSurfaceGap(required = it, current = engineApi) }
    }

/** 导入结果（[ModImportController.import] 的唯一出口；失败不抛，折成 [Failed] 上屏）。 */
sealed interface ModImportOutcome {

    /** 导入成功：补丁产物已落 `mods/`。 */
    data class Imported(val detail: ImportedPatchDetail) : ModImportOutcome

    /** 导入失败（UI 报错页原样展示 [message]，含函数名 + 文件:行的编译错误不截断）。 */
    data class Failed(val kind: ModImportFailureKind, val message: String) : ModImportOutcome

    /**
     * 玩家取消了导入（B1）：**不是失败**，盘上零改动，UI 不上失败面。
     *
     * 只有「盘上零改动」的相位边界能被取消（令牌的封印边界，见 [ModImportCancellation.seal]）：
     * 过了写盘边界之后 `request` 一律无效、导入照常完成并报 [Imported]——盘上确实已经是新包，
     * 这时报取消就是撒谎。因此本态只可能出现在「解包 / 编译 / 转码」段。
     *
     * 折点唯一：`modImportEventFor` 把控制器抛出的 [ModImportCancelledException] 折成本态，
     * 再翻成 `ModImportEvent.ImportCancelled`（批路径在 [ModImportBatchRunner] 里截断循环）。
     */
    data object Cancelled : ModImportOutcome
}

/**
 * 一批选中包的导入结果（task-178：逐包顺序导入、坏包隔离）。
 *
 * [items] 逐项保留**选中顺序**（分组口径见 [ModImportController.importBatch]）：一个 zip
 * 整包 = 一项，多只直选散装源合成一项。每项的 [Item.outcome] 是该项自己的事务结果——
 * 好包是 [ModImportOutcome.Imported]（产物已落盘），坏包是 [ModImportOutcome.Failed]
 * （该项已独立回滚，后续项照跑）。
 *
 * [batchFailure] 只装「批级」失败：空选择（无项可跑）或批量循环本身异常；此时已完成项
 * 仍原样留在 [items]（绝不因循环收尾失败丢掉已经装好的包），UI 在逐项行之后追加这段失败。
 */
data class ModImportBatchOutcome(
    /** 逐项结果，顺序 = 选中顺序。 */
    val items: List<Item>,
    /** 批级失败（空选择 / 循环本身异常）；null = 循环正常跑完。 */
    val batchFailure: ModImportOutcome.Failed? = null,
    /**
     * 循环是不是被玩家取消截断的（B1）。
     *
     * 取消项**不进 [items]**：它没有事务结果，硬塞成一项就会在结果页多出一行「失败」，
     * 而取消不是失败。因此 [items] 里只有真正跑完的包（已提交 / 已独立回滚），
     * [succeededCount] / [failedCount] 仍如实反映「盘上发生了什么」。
     */
    val cancelled: Boolean = false,
) {
    /**
     * 一个批次项：一个 zip 整包，或一组直选的散装源文件（合成一个口上包编译）。
     *
     * [zipName] 是玩家可读的项名：zip 用 SAF 显示名；散装源组按 [ModImportCopy.nameListSeparator]
     * 连名（与成功页源文件清单同一种连法，不另造分隔符）。
     */
    data class Item(
        /** 玩家可读的项名（zip 文件名 / 散装源名清单）。 */
        val zipName: String,
        /** 该项自己的事务结果（成功含 [ImportedPatchDetail]；失败含人话消息）。 */
        val outcome: ModImportOutcome,
        /**
         * 单项重试（B2）的入参字节：**只对失败项非 null**（成功项的字节跑完即丢）。
         *
         * 为什么留：失败项的源在 A4 语义下没落盘（编译失败=源未动、更早的失败=还没到留档），
         * 玩家此刻唯一能修的就是重试一次；不含字节的「重试」只能让玩家重新选一遍文件，
         * 那叫「重选」不叫「重试」。纪律与 `pendingPasswordImport` 同一条：
         * 只保留「玩家还能重试」的载荷，且宿主关掉覆盖层时整批结果一起丢（不留账外载荷）。
         */
        val retryPicked: List<PickedModFile>? = null,
    )

    /** 成功项数（每个成功项 = 一个已独立提交的包）。 */
    val succeededCount: Int get() = items.count { it.outcome is ModImportOutcome.Imported }

    /** 失败项数。 */
    val failedCount: Int get() = items.size - succeededCount
}

/**
 * [ModImportController.compileToModule] 的产物：两件二进制 + 导入报告的计数面（不含落盘）。
 *
 * 字节已经过 [ErbModuleContainer] / [ManifestCodec] 编码，但调用方**仍须在落正式名前
 * 解码自检**（[ModRecompiler.replaceArtifacts] 的做法）：编码器坏字节不许进 `mods/rt2`。
 */
internal class CompiledModuleArtifacts(
    /** 包标识：由源落盘名集合算定（导入与重编都必须与盘上现役包同名）。 */
    val packageId: String,
    /** `.erbm` 容器字节（`ErbModuleContainer.encode`）。 */
    val erbmBytes: ByteArray,
    /** RT2 `.manifest` 字节（`ManifestCodec.encode`）。 */
    val manifestBytes: ByteArray,
    /** 导入报告面（计数 + 告警；与两件产物字节同一份编译结果）。 */
    val report: CompiledModuleReport,
)

/**
 * [CompiledModuleArtifacts] 的报告面：导入链 [ModImportController.import] 组装
 * `ImportedPatchDetail` 的计数/告警来源；重编链只用两件产物字节，不读报告面。
 */
internal class CompiledModuleReport(
    /** 模块函数总数（导入报告面）。 */
    val functionCount: Int,
    /** 声明式覆盖的函数数（导入报告面）。 */
    val overrideCount: Int,
    /** 本补丁新增指令数（已扣 base 基数）。 */
    val instructionCount: Int,
    /** 补丁定位用的入口函数名（装载期无语义，见 [ModImportController.firstFunctionNameOf]）。 */
    val entryFunction: String,
    /** 编译/符号表/改名告警（`result + symbol + rename` 序，导入链再并去重与迁移告警）。 */
    val parseWarnings: List<String>,
)

/**
 * [ModImportController.compileToModule] 的失败出口：kind 与 [ModImportFailureKind] 同值域，
 * 文案已按 [ModImportCopy] 取好语言（非主线程不再碰语言源）。
 *
 * 导入链 [ModImportController.import] 折回 [ModImportOutcome.Failed]；重编链
 * [ModRecompiler.recompileWith] 折回 `RecompileResult.Failed`。两边的共同承诺：
 * 抛本异常时**没有任何产物被写到正式名**（编译相位纯内存，落盘/替换只在成功路径发生）。
 */
internal class ModCompileException(
    val kind: ModImportFailureKind,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 异常原话段（`message ?: 类名`，控制器失败消息统一取法）：异常没有消息也没有类名的
 * 罕见形态按原字符串模板的渲染结果补成 "null"，保证收口前后逐字同形。原话本身是
 * 取证面（core 抛出的 detailMessage 保持原样不进文案表），只有外层的句子模板走
 * [ModImportCopy]。
 */
internal fun failureDetailText(e: Throwable): String = e.message ?: e::class.simpleName ?: "null"

// ------------------------------------------------------------------
// 纯函数辅助（internal：单测直接点名）
// ------------------------------------------------------------------

/**
 * 导入源的装载序：文件名序，[ModStore.compareNames]（ASCII 折叠、locale 无关）——
 * 与 ModStore / ModPatchLoader 三方同源（C1 TODO-⑥ 的调用方义务落在这里）。
 */
internal fun ModImportController.sortSourceFiles(files: List<PickedModFile>): List<PickedModFile> =
    files.sortedWith { a, b -> ModStore.compareNames(a.displayName, b.displayName) }
