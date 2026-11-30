package com.eratw.port.android

import kotlin.math.roundToInt

// 各相位的权重（= 实测耗时占比，取整到 0.4 精度；来源见 [ModImportStage] 的 KDoc）。
// 单独起名而不是裸字面量：一是权重表要能一眼校对，二是改相位顺序时不至于把两个数字看串。
private const val WEIGHT_UNPACK = 4f
private const val WEIGHT_SAVE_SOURCES = 3f
private const val WEIGHT_BASE_CONTEXT = 58f
private const val WEIGHT_SYMBOL_TABLE = 12f
private const val WEIGHT_COMPILE = 14f
private const val WEIGHT_ENCODE = 5f
private const val WEIGHT_STAGE_ASSETS = 2f
private const val WEIGHT_WRITE = 1f
private const val WEIGHT_VERIFY = 0.6f
private const val WEIGHT_MIGRATE = 0.4f

/** 比例 → 百分数（与 [ModImportStage.TOTAL_WEIGHT] 无关，纯单位换算）。 */
private const val PERCENT_SCALE = 100f

/**
 * 导入链的**阶段表**（进度条的唯一真相源）。
 *
 * ## 为什么阶段要细到 10 段
 * 进度条只需要「玩家看得懂的五段」，但性能取证需要「时间到底花在哪」。两者用同一套
 * 枚举、两种投影：枚举按真实相位切（含 `BASE_CONTEXT` / `SYMBOL_TABLE` 这种玩家不必
 * 知道的内部相位），玩家面文案只取 [display]（五段）。**不为了好看把相位合并掉** ——
 * 合并了就再也量不出「读 base 产物」占了多少。
 *
 * ## 权重怎么来的
 * 权重 = 真包（因幡帝海外版 V8，32 源）在本机的实测占比取整，见
 * `docs/agent/CONTRACT-IMPORT-UX.md` 的读数表。权重只影响进度条的**视觉速度**，
 * 不影响任何判定：估得不准最多是「走得不匀」，绝不会让导入多做或少做一步。
 */
enum class ModImportStage(val display: ModImportStageDisplay, val weight: Float) {
    /** 解包 zip / 认非 zip 容器（逐选中文件推进）。 */
    UNPACK(ModImportStageDisplay.READING, WEIGHT_UNPACK),

    /** 源 `.ERB/.ERH` 留档到 mods（逐文件推进）。 */
    SAVE_SOURCES(ModImportStageDisplay.READING, WEIGHT_SAVE_SOURCES),

    /** 读 base 产物：383 MB `program.erbc` mmap + 61 MB `program.meta` 侧车解析。 */
    BASE_CONTEXT(ModImportStageDisplay.COMPILING, WEIGHT_BASE_CONTEXT),

    /** 符号表：CSV 装载 + ERD + global-dims + 替换名字典。 */
    SYMBOL_TABLE(ModImportStageDisplay.COMPILING, WEIGHT_SYMBOL_TABLE),

    /** PatchCompiler 逐文件解析 + poison 收敛 + 发射。 */
    COMPILE(ModImportStageDisplay.COMPILING, WEIGHT_COMPILE),

    /** 转码 + 容器/清单编码。 */
    ENCODE(ModImportStageDisplay.COMPILING, WEIGHT_ENCODE),

    /** 资源面 / 媒体面 / 代码产物面扫描与暂存。 */
    STAGE_ASSETS(ModImportStageDisplay.WRITING, WEIGHT_STAGE_ASSETS),

    /** 四件套落盘（含 fsync）。 */
    WRITE(ModImportStageDisplay.WRITING, WEIGHT_WRITE),

    /** 读回校验。 */
    VERIFY(ModImportStageDisplay.FINISHING, WEIGHT_VERIFY),

    /** 存量 `.patch` 迁移（无存量时零耗时）。 */
    MIGRATE(ModImportStageDisplay.FINISHING, WEIGHT_MIGRATE),
    ;

    companion object {
        /** 权重总和（分母）：加阶段必须同步这里，否则进度条永远走不满。 */
        const val TOTAL_WEIGHT: Float = 100f

        /** 按权重累计出的「已走完前面所有阶段」的比例。 */
        fun completedBefore(stage: ModImportStage): Float {
            var sum = 0f
            for (s in entries) {
                if (s == stage) break
                sum += s.weight
            }
            return sum / TOTAL_WEIGHT
        }
    }
}

/**
 * `STAGE_ASSETS` 的分母：资源面 / 媒体面 / 代码产物面 —— **三个面**同相位推进。
 * 分母是「面」不是「文件」：每一面内部有多少条目只有它自己知道，逐文件播报会失真。
 */
const val STAGE_ASSET_FACES = 3

/**
 * 玩家面的五段（进度条上那句话）。枚举值即语义，文案在 [ModImportCopy] 的三语表里。
 */
enum class ModImportStageDisplay {
    /** 读取与解包源。 */
    READING,

    /** 编译补丁。 */
    COMPILING,

    /** 写入补丁产物。 */
    WRITING,

    /** 校验与收尾。 */
    FINISHING,
}

/**
 * 一发进度读数（跨线程传递的不可变快照）。
 *
 * [overall] 已含阶段权重与阶段内比例，UI 直接喂给进度条即可；[done]/[total] 只用于
 * 「第 12/32 个文件」这类细分读数（[total] = 0 表示本阶段不可细分）。
 */
data class ModImportProgress(
    val stage: ModImportStage,
    val overall: Float,
    val done: Int = 0,
    val total: Int = 0,
) {
    /** 百分比整数（显示用；向上取整避免开跑就显示 0% 长时间不动）。 */
    val percent: Int get() = (overall.coerceIn(0f, 1f) * PERCENT_SCALE).roundToInt()

    /** 本阶段是否可细分（可细分时 UI 才显示「12/32」）。 */
    val hasItems: Boolean get() = total > 0
}

/**
 * 进度发射器：控制器内部唯一的进度出口。
 *
 * 职责只有三件：记住「上一个阶段已走完」的累计权重、按阶段内比例折成 [ModImportProgress]、
 * 去重后交给 [sink]。**不发重复读数**（同阶段同进度），避免 UI 线程被无意义的
 * `runOnUiThread` 淹没；`sink` 为 null 时整条链零开销（重编路径就是 null）。
 *
 * B1 取消：[cancellation] 非 null 时，**[enter] 就是十个相位唯一的取消检查点** ——
 * 导入链的每个相位都经 `enter(...)` 进入（`UNPACK` :155、`SAVE_SOURCES` :437、
 * `BASE_CONTEXT`/`SYMBOL_TABLE`/`ENCODE` 在 `compileToModule`、`COMPILE` 在
 * `ModImportCompilePipeline.kt:116`、`STAGE_ASSETS`/`WRITE`/`VERIFY`/`MIGRATE` 在
 * `ModImportController`），所以检查收在这里既不漏相位，也不把取消判据散成十段 if。
 * 令牌的 [ModImportCancellation.seal] 生效后本检查自然放开（见该函数的「有效窗口」段）：
 * 检查点是一处，可停点由令牌的封印边界决定。
 */
class ModImportProgressTracker(
    private val sink: ((ModImportProgress) -> Unit)?,
    private val cancellation: ModImportCancellation? = null,
) {
    private var stage: ModImportStage = ModImportStage.UNPACK
    private var stageBase: Float = 0f
    private var done: Int = 0
    private var total: Int = 0
    private var lastEmitted: ModImportProgress? = null

    /**
     * 进入新阶段（上一阶段视作已走完）。[items] > 0 表示本阶段按条目推进。
     *
     * **取消检查点**：已请求取消 ⇒ 立刻抛 [ModImportCancelledException]，本相位里一个
     * 字节都还没动（调用点必须保证 `enter` 在动盘之前，见 [ModImportCancellation]）。
     */
    fun enter(next: ModImportStage, items: Int = 0) {
        cancellation?.throwIfRequested()
        stage = next
        stageBase = ModImportStage.completedBefore(next)
        done = 0
        total = if (items > 0) items else 0
        emit(force = true)
    }

    /** 本阶段推进一项（[count] 默认 1）。 */
    fun advance(count: Int = 1) {
        done += count
        emit(force = false)
    }

    /** 本阶段直接置为「已推进到 [value]」。 */
    fun advanceTo(value: Int) {
        done = value
        emit(force = false)
    }

    /** 本阶段收尾（不进入下一阶段时用；保证进度条走到本阶段末）。 */
    fun finishStage() {
        if (total > 0) done = total
        emit(force = true)
    }

    /** 整链收尾：强制打满 100%（正常路径早已到 99%+，这里只兜住四舍五入的尾巴）。 */
    fun complete() {
        stage = ModImportStage.entries.last()
        stageBase = ModImportStage.completedBefore(stage)
        total = if (total > 0) total else 0
        done = if (total > 0) total else done
        emit(force = true, clampFull = true)
    }

    private fun emit(force: Boolean, clampFull: Boolean = false) {
        val sink = sink ?: return
        val fraction = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 1f
        val overall = if (clampFull) 1f else (stageBase + stage.weight / ModImportStage.TOTAL_WEIGHT * fraction)
        val next = ModImportProgress(stage, overall.coerceIn(0f, 1f), done, total)
        if (!force && next == lastEmitted) return
        lastEmitted = next
        sink(next)
    }
}

/** 玩家面的阶段文案（三语表在 [ModImportCopy]；这里只做「阶段 → 词」的一处映射）。 */
fun ModImportCopy.stageText(display: ModImportStageDisplay): String = when (display) {
    ModImportStageDisplay.READING -> stageReading
    ModImportStageDisplay.COMPILING -> stageCompiling
    ModImportStageDisplay.WRITING -> stageWriting
    ModImportStageDisplay.FINISHING -> stageFinishing
}

/**
 * 导入链的协作式取消令牌（B1）：UI 线程 [request]，导入线程在**每个相位边界**
 * [throwIfRequested]。这是唯一的取消真源——不读线程中断、不看 UI 可见性（覆盖层关掉
 * 不等于取消，见 B1「关闭时二次确认」）。
 *
 * 为什么用令牌而不是 `Thread.interrupt()`：导入链里大量阻塞 IO（mmap 读 base、fsync、
 * 解压），中断语义要看具体 API，而相位边界是**盘面已知安全点**——事务（A1/A2）保证任何
 * 一个边界停下都不会留半成品。因此取消只在边界生效，链内不做抢占式打断。
 *
 * ## 取消的有效窗口：只到「盘上零改动」为止（B1 裁定 A 的附加判据②）
 * 相位边界里只有一部分是真正可停的：`STAGE_ASSETS` 起盘上开始出现**非事务面**
 * （`.assets` / 媒体 / 代码产物的 tmp 暂存目录，角色模板目录的换名，代码产物 commit）——
 * 这些都不在四件套事务（[com.eratw.port.android.ModArtifactTransaction]）里，A1 只在四件套
 * 提交失败时补偿代码产物面，中途放弃会留下没人回收的半套。故导入链在进入这一相位时调
 * [seal]：**此后的取消请求一律无效**（导入照常跑完并报成功——盘上确实已经是新包，报取消
 * 就是撒谎）。取消因此只在「解包 / 编译 / 转码」这些纯计算相位生效，那正是 93% 的耗时。
 *
 * 线程安全：[request] 可来自任意线程（生产 = UI 线程），[isRequested] 只增不减；
 * [seal] 与 [request] 之间用 CAS + 读序保证「先 request 后 seal ⇒ 取消作废」。
 *
 * @param parent 上层令牌（见下）；常驻为 null（一次导入一个令牌）。
 * @param onDiagnostic 诊断出口（生产不传；测试可收集），取消本身不产生异常日志。
 */
class ModImportCancellation(
    /**
     * 上层令牌：**批导入专用**（每项一个子令牌，取消请求由父令牌广播下来）。
     *
     * 为什么需要父子：封印（[seal]）是「这一条导入链已经过了写盘边界」，它只能对**一次**
     * import 调用生效。一批 N 项共用一个令牌时，第 1 项写盘就把令牌封印了，第 2..N 项
     * 从此再也取消不了——那是语义漏洞。子令牌只封印自己（[isSealed] 读自己的），
     * [isRequested] 则读「自己或父」，于是：第 1 项写完不影响后续项的取消能力，
     * 而玩家在第 1 项写盘之后按的取消仍会把后续项停掉。
     *
     * 放在第一个形参是因为 [onDiagnostic] 要留在最后（既有调用点用尾随 lambda 传诊断口）。
     */
    private val parent: ModImportCancellation? = null,
    private val onDiagnostic: (String) -> Unit = {},
) {
    private val requested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sealed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 是否已请求取消（只读；请求不可撤销，但可被 [seal] 作废；父令牌的请求同样算数）。 */
    val isRequested: Boolean
        get() = requested.get() || parent?.isRequested == true

    /** 是否已过取消窗口（[seal] 之后为 true；此时 [request] 与 [throwIfRequested] 都是 no-op）。 */
    val isSealed: Boolean
        get() = sealed.get()

    /** 请求取消（幂等；重复调用只记一次；已 [seal] 则整个请求无效）。 */
    fun request() {
        if (sealed.get()) {
            onDiagnostic("导入取消请求已过期（导入已过写盘边界），忽略")
            return
        }
        if (requested.compareAndSet(false, true)) onDiagnostic("导入取消已请求")
    }

    /**
     * 关闭取消窗口：导入链跨过「盘上零改动」边界时调用一次（生产 = 进入 `STAGE_ASSETS` 之前）。
     *
     * 语义是**单向**的：seal 之后再 [request] 无效，已请求的取消也一并作废——盘上已有新产物，
     * 此时停下只会得到「报了取消但包已装好」的假面。幂等。
     *
     * **只封印自己，不封印父/子**：批导入里每项一个子令牌，第 1 项写盘不影响第 2..N 项的
     * 取消能力（见构造器的 [parent] 段）。
     */
    fun seal() {
        if (sealed.compareAndSet(false, true)) onDiagnostic("导入取消窗口已关闭（进入写盘段）")
    }

    /**
     * 相位边界检查：已请求取消就抛 [ModImportCancelledException]。
     *
     * 调用点必须在**进入相位后、动盘之前**：这样取消不会留下半套产物（A1/A2 的事务
     * 语义只在提交段内保证回滚，相位边界的取消必须自己保证「还没开始就不开始」）。
     * 已 [seal]（过了写盘边界）⇒ 恒不抛：那一侧的相位边界不再是可停点。
     */
    fun throwIfRequested() {
        if (sealed.get()) return
        if (isRequested) throw ModImportCancelledException()
    }
}

/**
 * 玩家取消导入的控制流异常（只在导入链内部流转，不跨出 app 侧的 `modImportEventFor`）。
 *
 * 之所以用异常而不是每步返回 Result：十处相位边界都要「立刻停」，异常是唯一不把
 * 取消判据散成十段 if 的写法；**折点只有一处**——`modImportEventFor` 把 `import(...)`
 * 抛出的本异常折成 `ModImportOutcome.Cancelled`（批路径在 `ModImportBatchRunner` 里按同一
 * 语义截断循环），不落在控制器内部：控制器里还有迁移相位对 `import` 的**递归**调用，
 * 在那里 catch 会把「取消」误当成一次失败写进告警清单。
 */
class ModImportCancelledException : RuntimeException("导入已取消")

