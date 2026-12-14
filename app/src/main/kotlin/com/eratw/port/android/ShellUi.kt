package com.eratw.port.android

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs

import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.eratw.port.android.hybrid.HybridOverlaySlot
import com.eratw.port.android.hybrid.HybridOverlayState
import com.eratw.port.core.host.ConsoleOption
import com.eratw.port.core.host.OptionOrigin
import com.eratw.port.core.host.PALETTE_MIN_SWATCH_RUN
import com.eratw.port.core.host.paletteSwatchMask
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellField
import com.eratw.port.android.ui.design.ShellShape
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.android.ui.design.ShellMotion
import com.eratw.port.android.portrait.PortraitShellContent
import com.eratw.port.platform.input.InputBarState
import com.eratw.port.render.canvas.CanvasConsoleView
import com.eratw.port.render.input.MacroKeys
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin
import com.eratw.port.android.ui.EratwButtonRow
import com.eratw.port.android.ui.EratwDialogCard
import com.eratw.port.android.ui.EratwFilledButton
import com.eratw.port.android.ui.EratwInk
import com.eratw.port.android.ui.EratwPixelFont
import com.eratw.port.android.ui.EratwQuietButton
import com.eratw.port.android.ui.EratwText
import com.eratw.port.android.ui.EratwTextTone

/**
 * 壳层 UI 的全部可观测量（2026-10-23 起壳层用 Jetpack Compose）。
 *
 * 只由 UI 线程写（`pump` / ticker / 点击回调）；Compose 侧读同一份 `mutableStateOf`。
 * **游戏画面不在这里**：`CanvasConsoleView` 经 `AndroidView` 嵌入，仍是原来的
 * 自绘 View（60fps + 脏矩形），本状态只承载输入条/选项栏/宏条这类壳数据。
 */
class ShellState {
    /** 输入框文本（受控）。 */
    var input by mutableStateOf("")

    /**
     * 输入框提示语（按等待类型/宿主状态变化）。
     *
     * 初始值走文案表中文档（ShellState 无 Context 可判语言；运行时立刻被
     * [com.eratw.port.platform.input.InputHint] 按等待类型覆盖，缺省档只在首帧可见）。
     */
    var hint by mutableStateOf(PortraitShellCopy.ZH.inputHintDefault)

    /** 是否在等整数输入：决定要不要弹数字键盘。 */
    var numberKeyboard by mutableStateOf(false)

    /**
     * 是否停在「按任意键继续」页（WAIT 系：`PRINTW` / `PRINTFORMW` / `WAIT` / `WAITANYKEY`）。
     *
     * 原版这类页面**屏上不印任何 `[N]`**，推进方式是「点一下画面」或敲任意键
     * （`MainWindow.cs:806`：`IsWaitingEnterKey && selectedString == null` ⇒ 左键
     * `PressEnterKey`，`:818-820`；`IsWaitingEnterKey` 只对 `EnterKey` / `AnyKey` 为真，
     * `EmueraConsole.cs:324-343`）。触摸端没有回车键，「点画面」也没有视觉暗示，
     * 于是玩家会以为这一页**没有退出键**、只能自己去手输（2026-10-29 玩家反馈：
     * 钓鱼列表看完最下面没有可点的退出键，也没提示）。
     *
     * 壳层据此在选项栏底部常驻一枚「继续」脚钮（见 [ContinueButton]），把原版那条
     * 隐式的「点任意处」通道显式化；提示语同步换成 [com.eratw.port.platform.input.InputHint.CONTINUE]。
     */
    var awaitingAnyKey by mutableStateOf(false)

    /**
     * 跳过开关（默认关）：当前这一局是否持续快进正文。
     *
     * 语义照原版右键/`Esc` 的 `MesSkip`（`MainWindow.cs:814-816` → `EmueraConsole.cs:1371-1373`）：
     * 开着时 [MainActivity.refreshShell] 在每个「按任意键继续」等待点补一条 skip，引擎按
     * `:1451-1456` 的循环一口气跑过所有 `NeedValue=false` 的等待，撞到取值等待（指令菜单）
     * 自停；`FORCEWAIT` 的 `stopMesSkip` 刹车页不跳（同 `:1453` 的 `!inputReq.StopMesskip`）。
     * 只活在本次会话，不落盘；进游戏时缺省关。
     */
    var skipping by mutableStateOf(false)

    /**
     * 当前等待请求的宏预填开关（WIRE-5 / C-MACRO-FLAG@1）—— **镜像**，非独立真源。
     *
     * [MainActivity.refreshShell] 每帧从 `InputBarState.macroEnabled`（⇐
     * `host.pendingRequest()?.macroEnabled`）刷进来，与 [awaitingAnyKey] 同一条纪律。
     * 缺省 true = 允许宏预填；false ⇒ 宏条按钮点下去不预填（[MacroKeys.prefillAllowed]）。
     * 真源始终是 `InputRequest.macroEnabled`（R4-AC3）。
     */
    var macroEnabled by mutableStateOf(true)

    /**
     * 输入条是否展开（2026-10-23 负责人定调：**默认隐藏**，往上滑或点底部小凸边才出现）。
     *
     * 收起时机：提交成功、上拖抓握条、点画面其它处；**失焦**静置 15s 才自动收起，
     * 有焦点（正在打字/输入法组合）时永不自动收 —— 见 [EratwShell] 的 LaunchedEffect。
     */
    var inputVisible by mutableStateOf(false)

    /**
     * 输入框当前是否持有焦点（软键盘/输入法组合态）。
     *
     * 静置自动收起的唯一豁免：**有焦点时不收**。中文输入法的拼音候选还没上屏时
     * `state.input` 不会变化，旧实现只按 `(inputVisible, input)` 重置 5s 计时，
     * 玩家打了 5 秒拼音就被收掉输入条。
     */
    var inputFocused by mutableStateOf(false)

    /** 右侧选项栏是否展开（设置旁螺旋图标控制，状态持久化到 `UiPrefs`）。 */
    var railVisible by mutableStateOf(true)

    /**
     * 右侧选项栏按钮的大小档（设置页「选项按钮大小」，持久化到 `UiPrefs`）。
     *
     * 只是几何：栏宽/按钮高/字号由 [railMetricsOf] 按这一档算。引擎不认识它，
     * 所以改档**不需要重开会话** —— [MainActivity] 在 onCreate/onResume 把最新值镜像进来，
     * 从设置页回到游戏的第一帧就是新大小。
     */
    var railButtonSize by mutableStateOf(UiPrefs.DEFAULT_RAIL_BUTTON_SIZE)

    /**
     * 右侧选项栏布局模式（设置页「右栏布局」，持久化到 `UiPrefs`）。
     *
     * 只是壳层摆法（行内横滑/竖列折行/完全展开）：布局纯函数是
     * [railLayoutOf]，引擎不认识它，改档不需要重开会话 —— [MainActivity] 在
     * onCreate/onResume 把最新值镜像进来，回到游戏的第一帧就是新摆法。
     */
    var railLayout by mutableStateOf(UiPrefs.DEFAULT_RAIL_LAYOUT)

    /**
     * 每行最多按钮数（1..6，设置页「每行最多按钮数」，真源 `UiPrefs.railChipsPerRow`）。
     * 三档布局模式通用：行内横滑档 = 超过它才滚动，竖列/完全展开 = 按它折行/定宽。
     */
    var railChipsPerRow by mutableStateOf(UiPrefs.DEFAULT_RAIL_CHIPS_PER_ROW)

    /**
     * 常用置顶的提交值有序列表（设置页「常用置顶管理」+ 右栏长按置顶，真源 `UiPrefs.railPinned`）。
     *
     * 常用区的显示规则（硬规则，代数在 [RailOptionRules.visiblePinnedOf]）：只显示
     * **当前屏上存在同值按钮**的置顶项，标签用当前屏实时文案 —— 屏上没有就整条不出现。
     */
    var railPinned by mutableStateOf<List<String>>(emptyList())

    /**
     * 快捷宏（玩家自定义的 era 指令集串，真源 `UiPrefs.quickMacros`）。
     *
     * 右栏常用区的「快捷宏」小节按这张表逐枚全宽渲染（竖屏指令盘同理）；点一枚 =
     * 「玩家打出这段指令集 + 回车」→ `submitInput(content, clickIntent = false)` →
     * `GameHost.submit` → 引擎侧按 `\n` 分段逐段提交（`QueueInputSink.submit`）。
     * 壳层不预切分、不预剥 `\e`（锚 `EmueraConsole.cs:1429-1438`）。
     *
     * 与置顶的差别：置顶是「把屏上的按钮钉到常驻区」（硬规则 = 屏上有同值按钮才显示），
     * 宏是玩家自己写的串，**跨屏常驻**、不依赖当前屏候选。
     */
    var quickMacros by mutableStateOf<List<RailOptionRules.QuickMacro>>(emptyList())

    /** 本屏被「右栏过滤」藏掉的枚数（计数行「已隐藏 {1}」的读数；0 = 不追加）。 */
    var railHiddenCount by mutableStateOf(0)

    /**
     * 屏幕方向是否被锁住（右上角键盘旁的方向锁控制；会话级，不持久化）。
     *
     * true = 冻在锁定那一刻的方向，不随传感器翻转/转竖屏；false = 方向权交还
     * manifest 的 `sensorLandscape`。切换由 [MainActivity] 写 `requestedOrientation`
     * 完成，这里只镜像开关供图标着色/读屏。
     */
    var orientationLocked by mutableStateOf(false)

    /**
     * 竖屏 HUD 的「状态详情」抽屉展开态（竖屏设计稿 §3.6.1 ⑤/⑥）。
     *
     * 只在 `EratwShell` 的竖屏分支读写（横屏路径不读不写，§1.3 横屏零改动）；
     * 跨屏复位在竖屏分支的形态接线里做（每次形态变化收起，§9 检查单「无残留态」）。
     */
    var hudOpen by mutableStateOf(false)

    /**
     * 竖屏指令盘展开态（竖屏设计稿 §4.3）。
     *
     * 只在 `EratwShell` 的竖屏分支读写（横屏路径不读不写）。G0 自动展开、跨屏复位与
     * `UiPrefs.command_tray_open` 的读写都在竖屏分支接线；这里只是壳层可观测的运行态
     * ——盘的开合只跟用户开关，不跟 chips 扫描抖动（竖屏设计稿 §10-4）。
     */
    var trayOpen by mutableStateOf(false)

    /** 右侧选项栏候选（来自引擎的 `GameHost.currentOptions()` 快照；空 = 不显示）。 */
    var chips by mutableStateOf<List<ConsoleOption>>(emptyList())

    /**
     * 长按按钮弹出的提示原文（HTML `<button title='…'>`；null = 不显示）。
     *
     * 原版 PC 靠鼠标悬停把 `title` 当 ToolTip 显示（`EmueraConsole.cs:1891-1917`）；
     * 安卓没有 hover，由 [MainActivity] 的长按回调写这里，壳层点任意处关闭。
     */
    var tooltip by mutableStateOf<String?>(null)

    /** 宏条：当前组的宏（label → 内容）。 */
    var macros by mutableStateOf<List<ShellMacro>>(emptyList())

    /** 宏组名（点它切换组）。 */
    var macroGroupLabel by mutableStateOf("")

    /** 首启/重启装载期：true 时显示 Compose 加载覆盖层（进度条）。 */
    var loading by mutableStateOf(false)

    /** 加载覆盖层的标题行（`正在解包…` / `正在装载 erbc.v1…` 等）。 */
    var loadingTitle by mutableStateOf("")

    /** 解包进度（0f..1f）；null = 未知总量，进度条走 indeterminate。 */
    var progress by mutableStateOf<Float?>(null)

    /** 进度条下方的明细行（`已解包 1234/3971 条`）。 */
    var progressText by mutableStateOf("")

    /** 失败文案（非 null 时显示失败覆盖层 + 重试按钮）。 */
    var failure by mutableStateOf<String?>(null)

    /**
     * 这一屏按哪一族讲（标题与说明句都由它选，判据见 [FailureScreenKind]）。
     *
     * 缺省 LOAD：`failure` 非 null 时界面侧一定先被 `renderFailureIfNeeded` 置过位，
     * 这一枚只是让状态对象单独拿出来用（预览/测试）时不至于说出「包坏了」。
     */
    internal var failureKind by mutableStateOf(FailureScreenKind.LOAD)

    /**
     * 失败屏上「回到标题」是否可点（GOTOTITLE-CHANNEL）。
     *
     * 与原版菜单的两道拒绝同口径（`MainWindow.cs:1079-1104`）：装载/标题级硬失败没有
     * 可复活的会话，按钮就不点亮，免得点下去只是把同一张失败屏再刷一遍。
     */
    var failureCanBackToTitle by mutableStateOf(false)

    /**
     * 失败屏「少占内存再试」是否点亮（2026-10-28 低端机 OOM）。
     *
     * 只有「内存不够」族失败才亮（预检拒载 / 装载中真 OOM 两族都亮，`GameHost.canRetryCompat`）：
     * 只有这一族失败换省内存档才有意义 —— 格式坏/文件缺失重装多少遍都一样。
     * **亮不等于会自动降档**：自动降档只认乙族（见 [shouldAutoRetryCompat]）。
     */
    var failureCanRetryCompat by mutableStateOf(false)

    /**
     * 失败屏「复制报告 / 分享报告」是否点亮（方案① 报错收集）：
     * 本次失败落出了报告文件（`GameHost.lastReportFile`）才亮，免得点了没东西可给。
     */
    var failureReportReady by mutableStateOf(false)

    /**
     * 失败屏「结束应用」是否点亮：重试已经试过一回还是失败、或失败本身就是「等不到上一局让出堆」。
     * 判据在 [failureActions]，与其余出口同源，不在 Activity 里各写一遍。
     */
    var failureCanExitApp by mutableStateOf(false)

    /**
     * 那颗出口按下去是**重启**还是只是结束（判据见 [failureActions] 的 `exitIsRestart`）。
     *
     * 只有「上一局的内存还没释放」这一屏为 true：那一屏的出路本来就是「换一个干净进程」，
     * 手把手让玩家自己去桌面找图标没有任何收益。其余失败族保持「结束应用」——
     * 玩家可能只是想先退出去干别的，替他把应用再拉起来是自作主张。
     */
    var failureExitIsRestart by mutableStateOf(false)

    /** 失败屏的额外说明行（null = 不占屏）。当前只有一句：重试已试过一回，再说清它为什么不会变。 */
    var failureNote by mutableStateOf<String?>(null)

    /**
     * 冷启补报的「上次异常退出」报告（`RunWatch.consumeDirtyExitReportFile` 镜进来）；
     * null = 没有。只承接**在屏前死掉**那一类（后台被系统回收不算，见 `RunTrail.MARK_BACKGROUND`）。
     * 玩家点掉提示卡（复制 / 分享 / 知道了）后清空。
     */
    var pendingDirtyExitReport by mutableStateOf<java.io.File?>(null)
}

/**
 * 脏退出报告提示要不要上屏（`DirtyExitReportDialog` 的唯一判据）。
 *
 * 三道闸都该过才弹：装载没在转（不盖进度）、不在失败屏（那张屏有自己的报告出口，
 * 两张报告卡同屏互相抢话）、报告文件真实存在（点了得有东西可给）。
 */
internal fun dirtyExitNoticeVisible(loading: Boolean, failure: String?, report: java.io.File?): Boolean =
    !loading && failure == null && report?.isFile == true

/** 一枚宏：`label` 显示在宏条上，`content` 是点下去要预填的文本（原版 F 键宏语义）。 */
data class ShellMacro(val label: String, val content: String)

/**
 * 右侧选项栏的一档几何：栏宽 + 按钮高 + 标题/角标字号。
 *
 * 由设置页的「选项按钮大小」（[UiPrefs.RailButtonSize]）选档，[railMetricsOf] 换算成实际尺寸。
 * **一档只在此处定义一次**：按钮宽、收起位移、角标让位全部从它推导，
 * 免得几个常量各改各的，把「三枚正好铺满一行」这条契约改崩
 * （`ShellUiRailGeometryTest` 钉的就是每一档的这条契约）。
 *
 * @property railWidth 整栏宽度（不含与屏右沿的留白，见 [RAIL_END_PADDING]）
 * @property buttonHeight 一行内按钮的高度（选项按钮与「继续」脚钮同值）
 * @property labelTextSize 标题字号
 * @property badgeTextSize 右上角序号角标的字号
 * @property badgeDigitWidthDp 角标**单个数字**的占宽（dp）：约 0.55×角标字号（8sp 实测约 4dp，
 *   取 4.5dp 留余量），按本档角标字号等比给出，见 [railBadgeReserve]
 */
internal data class RailMetrics(
    val railWidth: Dp,
    val buttonHeight: Dp,
    val labelTextSize: TextUnit,
    val badgeTextSize: TextUnit,
    val badgeDigitWidthDp: Float,
)

/** 整栏与屏右沿的留白，落在 `railWidth` **之外** ⇒ 栏的实际占地 = 栏宽 + 这份留白。 */
internal val RAIL_END_PADDING = 4.dp

/** 栏内行距，同时也是行内按钮之间的间距。 */
internal val RAIL_ROW_SPACING = 4.dp

/**
 * 四档几何表（2026-10-29 加「选项按钮大小」设置项）。
 *
 * 标准档就是加设置项之前唯一的那一档：栏宽 232dp（玩家反馈「三枚并排过小、标题看不清」后
 * 从 200dp 加宽）、高 28dp、标题 10sp —— 缺省选它，老玩家的界面不变。
 *
 * 上限停在 300dp 的理由是**画布占比**而不是dp 数本身：游戏锁 `sensorLandscape`
 * （AndroidManifest.xml:44），画布是横着的那一边（2400×1080 那台约 800dp 宽），
 * 300dp 占 37%；再宽就快把正文盖光了 —— 那种需求该收栏（螺旋图标），不该靠放大。
 * 窄画布（小窗、折叠屏外屏）由 [railMetricsFitting] 再夹一刀，不在表里夹：
 * 表是玩家选的那一档的**名义尺寸**，设置页预览要照它画，夹过就不准了。
 */
internal fun railMetricsOf(size: UiPrefs.RailButtonSize): RailMetrics = when (size) {
    UiPrefs.RailButtonSize.SMALL -> RailMetrics(176.dp, 24.dp, 9.sp, 7.sp, 4.0f)
    UiPrefs.RailButtonSize.NORMAL -> RailMetrics(232.dp, 28.dp, 10.sp, 8.sp, 4.5f)
    UiPrefs.RailButtonSize.LARGE -> RailMetrics(268.dp, 32.dp, 12.sp, 10.sp, 5.4f)
    UiPrefs.RailButtonSize.XLARGE -> RailMetrics(300.dp, 38.dp, 14.sp, 11.sp, 6.3f)
}

/** 右栏最多允许盖住画布宽的比例（浮层不许吃掉正文）。 */
internal const val RAIL_MAX_WIDTH_FRACTION = 0.6f

/** 夹宽之后的下限：再窄三枚并排就没法读，那种情况该收栏而不是压窄。 */
internal val RAIL_MIN_FIT_WIDTH = 132.dp

/**
 * 按**当前可用宽**把选中的档位夹一遍（机型自适应就落在这里）。
 *
 * 横屏手机上这一刀基本不生效（800dp 画布 × 0.6 = 480dp > 最宽一档 300dp），
 * 生效的是小窗模式 / 折叠屏外屏这类窄画布：不夹的话「特大」会把正文整块盖住，
 * 玩家看到的是满屏按钮、没有游戏画面。
 *
 * 只改 `railWidth` 一个字段：按钮宽、收起位移、角标让位全部是从它派生的
 * （[railButtonWidth] / [railCollapseOffset] / [railBadgeReserve]），
 * 所以夹完之后「三枚正好铺满一行」这条契约仍然逐档成立（`ShellUiRailGeometryTest` 连夹后的值一起钉）。
 */
internal fun railMetricsFitting(metrics: RailMetrics, availableWidth: Dp): RailMetrics {
    val cap = (availableWidth * RAIL_MAX_WIDTH_FRACTION).coerceAtLeast(RAIL_MIN_FIT_WIDTH)
    return if (metrics.railWidth <= cap) metrics else metrics.copy(railWidth = cap)
}

/** 系统字体放大时，按钮高度在行高之外要留的余量（dp）。 */
private const val RAIL_TEXT_HEIGHT_MARGIN_DP = 6f

/** 一行的行高 ≈ 字号 × 1.35（随包像素体的实测比例，留的是 ascender/descender 的差）。 */
private const val RAIL_LINE_HEIGHT_FACTOR = 1.35f

/**
 * 按**系统字体缩放**把档位的竖向尺寸放开（机型自适应的另一半）。
 *
 * 档表里的字号是 `sp`、按钮高是 `dp`：玩家在系统设置里把字体调大（vivo / MIUI 的字号滑杆最高到 2×）
 * 时，字会长而按钮不会 —— `maxLines = 1` 的标题就会被上下裁掉，序号角标也会盖到标题尾字上
 * （角标的让位宽度按 `dp` 算，数字却长宽了）。这里只放开**跟字号同源的两项**：
 * 按钮高取「档位值」与「字号折成 dp 后的行高 + 余量」里较大的那个，角标单个数字的占宽等比放大。
 *
 * 栏宽**不跟着长**：宽度是玩家选的那一档对画面的占比，放大字号不该让右栏多吃画布
 * （横向挤不下自有省略号兜底，且真有需求该换档位）。
 * `fontScale ≤ 1` 原样返回：系统把字体调小不该让按钮跟着变矮（点击目标会掉到不可用）。
 */
internal fun railMetricsForFontScale(metrics: RailMetrics, fontScale: Float): RailMetrics {
    val scale = fontScale.coerceAtLeast(1f)
    if (scale == 1f) return metrics
    val textHeight = (metrics.labelTextSize.value * scale * RAIL_LINE_HEIGHT_FACTOR + RAIL_TEXT_HEIGHT_MARGIN_DP).dp
    return metrics.copy(
        buttonHeight = maxOf(metrics.buttonHeight, textHeight),
        badgeDigitWidthDp = metrics.badgeDigitWidthDp * scale,
    )
}

/**
 * Horizontal-scroll baseline: three fixed-width buttons fill the rail.
 * This is not a per-row cap by itself; ordinary rows scroll when they exceed
 * the per-row count in effect（缺省 3，玩家可在设置里调 1..6，真源 `UiPrefs.railChipsPerRow`）。
 */
internal const val RAIL_MAX_CHIPS_PER_ROW = 3

/**
 * 一行 N 枚时每枚的宽度（N 枚 `weight(1f)` 的等分结果一致）。
 * 行内按钮间距是 [RAIL_ROW_SPACING]，N 枚之间共 N-1 处 ⇒ 宽度 = (栏宽 - (N-1) 处间距) / N。
 * 单参版本 = 缺省三枚（几何契约与设置页预览的基准档）。
 */
internal fun railButtonWidth(railWidth: Dp, perRow: Int): Dp =
    (railWidth - RAIL_ROW_SPACING * (perRow.coerceAtLeast(1) - 1)) / perRow.coerceAtLeast(1).toFloat()

internal fun railButtonWidth(railWidth: Dp): Dp = railButtonWidth(railWidth, RAIL_MAX_CHIPS_PER_ROW)

/**
 * 收起时整栏要平移的距离：必须盖住栏的**实际占地**（栏宽 + 右留白），否则收起后
 * 最左一列仍露在屏内（2026-10-26 真机反馈过的虫，旧值写死 168dp 而栏宽 196dp 时撞的就是这条）。
 */
internal fun railCollapseOffset(railWidth: Dp): Dp = railWidth + RAIL_END_PADDING + 8.dp

/** 角标右内边距（数字之外的固定留白）。 */
private const val RAIL_BADGE_EDGE_DP = 2f

/**
 * 角标要给标题让出的宽度：按序号**位数**算，长序号（存档页有 10000 这类）也不会压到
 * 标题尾字；上界取「**该行实际按钮宽**的三分之一」—— 再让就不是截断标题，而是把标题吃光了。
 *
 * [perRow] 是**这一行实际摆几枚**（1 = 整宽单列，如常用置顶/快捷宏；N = 均分或定宽）。旧实现
 * 固定按「一行三枚」算上限，玩家把「每行最多按钮数」调到 5~6 后真按钮只有 35dp 左右，
 * 而让位上限仍按 74dp 的三分之一算（≈24dp）⇒ 标题被挤到 3dp、只剩省略号（2026-11-11 复查）。
 */
internal fun railBadgeReserve(
    digits: Int,
    metrics: RailMetrics,
    perRow: Int = RAIL_MAX_CHIPS_PER_ROW,
): Dp =
    ((RAIL_BADGE_EDGE_DP + metrics.badgeDigitWidthDp * digits.coerceAtLeast(1)).dp)
        .coerceAtMost(railButtonWidth(metrics.railWidth, perRow) * 0.32f)

/**
 * 右侧栏按钮的统一形状与内边距：选项按钮与「继续」脚钮共用一套，
 * 避免两处各写一份数值后走形（2026-10-29 回滚四档网格后统一）。
 * 尺寸类的数值（高/字号/栏宽）随档位变，见 [railMetricsOf]。
 */
private val RAIL_BUTTON_SHAPE = ShellShape.Chip
private val RAIL_BUTTON_CONTENT_PADDING =
    androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp)

/**
 * 两套启动屏共用的品牌字：字号 24 / 行高 30，只差字距与字族（像素屏用点阵等宽、现代屏用系统字）。
 *
 * 以前是 24sp 与 25sp 两个值：同一块「eraThe World」在两套皮肤间会跳 1sp，截图对比时看得出来。
 * 品牌字只该有一个尺码。
 */
private val BOOT_TITLE_TYPE = ShellType.Title.copy(fontSize = 24.sp, lineHeight = 30.sp)

/** 像素屏标题字距（点阵字本身宽，2sp 已够撑开）。 */
private val BOOT_TITLE_LETTER_SPACING = 2.sp

/** 现代屏标题字距（细字重，3sp 才立得住）。 */
private val MODERN_BOOT_TITLE_LETTER_SPACING = 3.sp

/** 现代屏副标题字距。 */
private val MODERN_BOOT_LETTER_SPACING = 2.sp

/**
 * 加载页主标题（本次打包的游戏名）的自适应字阶。
 *
 * 24sp 定版是给 eraThe World（12 个半角位）准备的；打包的游戏名长短差很大
 * （`eraAV` 5 位 ~ `eratw画蛇添足版4.980` 约 22 个半角位），300/320dp 画布里
 * 按显示宽度收三档，避免折行破版。只影响加载页，不碰其他 `ShellType.Title` 用点。
 */
private fun bootTitleStyle(name: String): TextStyle {
    val width = bootDisplayWidth(name)
    val size = when {
        width <= 12 -> 24.sp
        width <= 18 -> 20.sp
        width <= 26 -> 17.sp
        else -> 14.sp
    }
    return BOOT_TITLE_TYPE.copy(fontSize = size, lineHeight = size * 1.25f)
}

/** 半角记 1、全角/汉字记 2 的近似显示宽度（只用于选字阶，不参与排版）。 */
private fun bootDisplayWidth(text: String): Int {
    var width = 0
    for (ch in text) width += if (ch.code < 0x1100) 1 else 2
    return width
}

/**
 * 加载页副标题与主标题去重。
 *
 * profile 的 `loadingHeadline` 缺省句式就是 `― 游戏名 ―`（`devtools/shell_profile.py:94`
 * 的回落分支），主标题改成游戏名后它会重复一遍。只去掉装饰符与空白后比较，命中即不显示；
 * 自定义 headline（带版本/汉化等额外信息）不与游戏名同形，照旧保留。
 */
internal fun loadingHeadlineForDisplay(gameName: String, headline: String): String {
    fun core(s: String) = s.filterNot { it == '―' || it == '—' || it == '-' || it.isWhitespace() }
    return when {
        headline.isBlank() -> ""
        core(headline).equals(core(gameName), ignoreCase = true) -> ""
        else -> headline
    }
}

/**
 * 失败屏标题：比壳层标题大一档（20/26），与「这一屏不是普通弹窗」的分量相称。
 * 颜色由调用侧点 [EratwInk.danger]，字阶在这里只有一个尺码。
 */
private val FAILURE_TITLE_TYPE = ShellType.Title.copy(fontSize = 20.sp, lineHeight = 26.sp)

/** 深绿半透明底 + 浅字；禁用态压暗（选项栏收起动画期间可见）。 */
@Composable
private fun railButtonColors() = ButtonDefaults.buttonColors(
    containerColor = Color(ARGB_RAIL_BASE),
    contentColor = EratwInk.text(),
    disabledContainerColor = EratwInk.railButton().copy(alpha = EratwInk.RAIL_BUTTON_DISABLED_ALPHA),
    disabledContentColor = EratwInk.textMuted(),
)

/**
 * 输入条提交的冷却窗（毫秒）：一次按下可能被输入法同时报成
 * `imeAction` + 按键事件（部分第三方输入法确实这么做），原版一次回车只交一条。
 */
private const val SUBMIT_DEBOUNCE_MS = 250L

/**
 * 右上角「跳过」快进双箭头的几何（相对 24dp 画布的比例）：两个尖角共用顶/中/底高度。
 *
 * 取值的视觉基准（2026-11-26 主人复查「别太突兀」）：左右邻座都是 24dp 画布、2.2px 描边，
 * 但实际墨迹不一样 —— 方向锁横向墨迹约 89%、键盘约 97%，旧参数（14%–78%）只有约 72%，
 * 明显偏小。现改成 10%–90%、纵向 24%–76%，墨迹约 88% × 59%，横向对齐方向锁、
 * 纵向对齐键盘内框；两枚尖角之间留一个描边多的空隙（路径间隙 3.84dp），不会糊成一条折线。
 * 提成常量同时过 detekt 的 MagicNumber —— 新字面量不在 baseline 里，写着会被当新增红。
 */
private const val SKIP_CHEVRON_TOP = 0.24f
private const val SKIP_CHEVRON_MID = 0.50f
private const val SKIP_CHEVRON_BOTTOM = 0.76f
private const val SKIP_CHEVRON_SPAN = 0.32f
private const val SKIP_CHEVRON_FIRST = 0.10f
private const val SKIP_CHEVRON_SECOND = 0.58f

/** 连续色块按钮进入**密集调色板模式**后的列数（16×8 的原版调色板折成 8×16）。 */
internal const val PALETTE_CHIPS_PER_ROW = 8

/** 一条游戏行至少要有这么多连续色块，才值得切成密集模式；低于此值仍按普通按钮排。 */
internal const val PALETTE_MIN_CHIPS_PER_ROW = PALETTE_MIN_SWATCH_RUN

/**
 * 右栏的一行：普通行（[paletteColumns] = null）或密集调色板行。
 *
 * 普通行两个摆法开关（布局模式由 [railLayoutOf] 按档折算进来，渲染端不重复判档）：
 * - [stretch] = true：行内按钮 `weight(1f)` 均分栏宽；false：定宽格子
 *   [railButtonWidth] 左起排（完全展开档的口径）。
 * - [scrollable] = true：行内横向滚动（行内横滑档超过每行枚数的游戏行）。
 */
internal data class RailLayoutRow(
    val chips: List<ConsoleOption>,
    val paletteColumns: Int? = null,
    val stretch: Boolean = true,
    val scrollable: Boolean = false,
)

/**
 * 右栏布局纯函数：按游戏显示行分组（调色板 run 仍切成 8 列密集行，三档都一样），
 * 普通段按 [mode] 摆：
 * - [UiPrefs.RailLayoutMode.ROW_SCROLL]（缺省）：一条游戏行 = 一行，超过 [perRow] 枚横向滚动；
 * - [UiPrefs.RailLayoutMode.COLUMN] 竖列：同一游戏行按 [perRow] 枚折行，行内仍均分，不横滑；
 * - [UiPrefs.RailLayoutMode.EXPANDED] 完全展开：同样按 [perRow] 枚折行，格子定宽左起排不拉伸。
 *
 * 单参版本是兼容垫片（竖屏指令盘与既有测试的口径：行内横滑、每行 3）。
 */
internal fun railLayoutOf(
    chips: List<ConsoleOption>,
    mode: UiPrefs.RailLayoutMode,
    perRow: Int,
): List<RailLayoutRow> {
    if (chips.isEmpty()) return emptyList()
    val effectivePerRow = perRow.coerceAtLeast(1)
    val out = ArrayList<RailLayoutRow>()
    val paletteMask = paletteSwatchMask(chips)
    var start = 0
    while (start < chips.size) {
        val serial = chips[start].lineSerial
        var end = start
        while (end < chips.size && chips[end].lineSerial == serial) end++
        appendRailLine(chips, paletteMask, start, end, mode, effectivePerRow, out)
        start = end
    }
    return out
}

/** 兼容垫片：旧行为（行内横滑、每行 3 枚）——竖屏指令盘与既有测试走这里。 */
internal fun railLayoutOf(chips: List<ConsoleOption>): List<RailLayoutRow> =
    railLayoutOf(chips, UiPrefs.DEFAULT_RAIL_LAYOUT, RAIL_MAX_CHIPS_PER_ROW)

/**
 * 只把同一游戏行里**连续 8 枚以上**色块识别为调色板，其余按钮无论有没有颜色都走普通行。
 *
 * 这样单个/少量彩色 `■`（普通开关、状态灯）不会被误判；调色板前后若还排着普通按钮，
 * 也只切出色块那一段，普通按钮仍按当前档的每行枚数排。
 */
private fun appendRailLine(
    chips: List<ConsoleOption>,
    paletteMask: BooleanArray,
    start: Int,
    end: Int,
    mode: UiPrefs.RailLayoutMode,
    perRow: Int,
    out: MutableList<RailLayoutRow>,
) {
    var normalStart = start
    var i = start
    while (i < end) {
        if (!paletteMask[i]) {
            i++
            continue
        }
        var runEnd = i + 1
        while (runEnd < end && paletteMask[runEnd]) runEnd++
        if (runEnd - i >= PALETTE_MIN_CHIPS_PER_ROW) {
            appendNormalRows(chips, normalStart, i, mode, perRow, out)
            var paletteStart = i
            while (paletteStart < runEnd) {
                val paletteEnd = minOf(paletteStart + PALETTE_CHIPS_PER_ROW, runEnd)
                out += RailLayoutRow(
                    chips = chips.subList(paletteStart, paletteEnd),
                    paletteColumns = PALETTE_CHIPS_PER_ROW,
                )
                paletteStart = paletteEnd
            }
            normalStart = runEnd
        }
        i = runEnd
    }
    appendNormalRows(chips, normalStart, end, mode, perRow, out)
}

private fun appendNormalRows(
    chips: List<ConsoleOption>,
    start: Int,
    end: Int,
    mode: UiPrefs.RailLayoutMode,
    perRow: Int,
    out: MutableList<RailLayoutRow>,
) {
    if (start >= end) return
    when (mode) {
        UiPrefs.RailLayoutMode.ROW_SCROLL -> {
            // 行内横滑：一条游戏显示行 = 一条 RailLayoutRow；超过 perRow 枚由 UI 横向滚动。
            // 不在这里按枚数拆行：玩家报的是选项没被识别，不是行内溢出。
            out += RailLayoutRow(
                chips = chips.subList(start, end),
                scrollable = end - start > perRow,
            )
        }
        UiPrefs.RailLayoutMode.COLUMN -> {
            // 竖列：同一游戏行超过 perRow 枚就折到下一行，行内仍均分宽度，不横滑。
            var i = start
            while (i < end) {
                val chunkEnd = minOf(i + perRow, end)
                out += RailLayoutRow(chips = chips.subList(i, chunkEnd), stretch = true)
                i = chunkEnd
            }
        }
        UiPrefs.RailLayoutMode.EXPANDED -> {
            // 完全展开：同样按 perRow 枚折行，格子定宽左起排、不拉伸，不横滑。
            var i = start
            while (i < end) {
                val chunkEnd = minOf(i + perRow, end)
                out += RailLayoutRow(chips = chips.subList(i, chunkEnd), stretch = false)
                i = chunkEnd
            }
        }
    }
}

/** 兼容旧消费点（竖屏指令盘 / 几何测试）：只要行内容，不要调色板列数元数据。 */
internal fun railRowsOf(chips: List<ConsoleOption>): List<List<ConsoleOption>> =
    railLayoutOf(chips).map { it.chips }

/**
 * 右栏按钮长按菜单的动作集（2026-11-11 自定义过滤 + 常用置顶接线）。
 *
 * - 置顶入口对**所有非色块**候选亮（`pinnableChips`，判据在 [RailOptionRules.pinMenuMaskOf]）；
 *   已置顶的候选菜单里换「取消置顶」。**不要照 [RailOptionRules.pinnableMaskOf] 收窄**：
 *   那条只收带编号指令（设置页历史候选的收录面），拿来当菜单判据会让 `[CONFIG]`、
 *   `地图切换` 这类无编号按钮只弹出「从右栏隐藏」一项，像置顶被过滤项挤掉了。
 * - 「从右栏隐藏」对每枚候选都亮（自定义过滤黑名单按标签记）。
 * - 纯展示场景（设置页预览）传 null，候选不弹菜单、也没有长按手势。
 */
internal class RailChipMenuSpec(
    val pinnedValues: Set<String>,
    val pinnableChips: Set<ConsoleOption>,
    val pinLabel: String,
    val unpinLabel: String,
    val hideLabel: String,
    val onPin: (ConsoleOption) -> Unit,
    val onUnpin: (ConsoleOption) -> Unit,
    val onHide: (ConsoleOption) -> Unit,
)

/**
 * 右栏的一枚候选按钮：短按提交、长按弹菜单（[menu] = null 时只有短按）。
 *
 * 菜单锚在按钮自己的布局节点上（DropdownMenu 以父 Box 定位），每枚候选各带一份
 * `expanded` 状态 —— 未展开时只多一个空锚点，20+ 候选整屏也没有额外开销。
 */
@Composable
private fun RailChipWithMenu(
    chip: ConsoleOption,
    metrics: RailMetrics,
    enabled: Boolean,
    menu: RailChipMenuSpec?,
    onOption: (String) -> Unit,
    /** 这一行实际摆几枚：角标让位的宽度上限按它算（见 [railBadgeReserve]）。 */
    perRow: Int = RAIL_MAX_CHIPS_PER_ROW,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    if (menu == null) {
        OptionChipButton(
            spec = OptionChipSpec(chip.label, chip.ordinal, chip.colorRgb.takeIf { !chip.isColorSwatch }),
            metrics = metrics,
            enabled = enabled,
            perRow = perRow,
            modifier = modifier,
            onClick = { onOption(chip.submitValue) },
        )
        return
    }
    var menuOpen by remember { mutableStateOf(false) }
    // 高度必须由外层 Box 自己给：`matchParentSize()` 的子件不参与父尺寸计算，
    // 而这里唯一的另一个子件 DropdownMenu 是 Popup（未展开时零布局节点）——
    // 若外层不给高，父 Box 会按 constraints.minHeight 定尺寸（=0），子件被
    // `Constraints.fixed(h=0)` 压扁，按钮连背景带文字一起被 clip 掉，且 0 高节点
    // 命中不到触摸（2026-11-11 复查发现的「右栏选项按钮全灭」根因）。
    Box(modifier = modifier.height(metrics.buttonHeight)) {
        OptionChipButton(
            spec = OptionChipSpec(chip.label, chip.ordinal, chip.colorRgb.takeIf { !chip.isColorSwatch }),
            metrics = metrics,
            enabled = enabled,
            perRow = perRow,
            modifier = Modifier.fillMaxSize(),
            onClick = { onOption(chip.submitValue) },
            onLongClick = { menuOpen = true },
        )
        // 收起选项栏时菜单必须一起消失：Popup 既不跟 offset 平移、也不看 enabled，
        // 少了这个 `&&` 会留下一个「悬在屏上、点了照样落盘」的幽灵菜单。
        DropdownMenu(expanded = menuOpen && enabled, onDismissRequest = { menuOpen = false }) {
            if (chip.submitValue in menu.pinnedValues) {
                DropdownMenuItem(
                    text = { Text(menu.unpinLabel) },
                    onClick = {
                        menuOpen = false
                        menu.onUnpin(chip)
                    },
                )
            } else if (chip in menu.pinnableChips) {
                DropdownMenuItem(
                    text = { Text(menu.pinLabel) },
                    onClick = {
                        menuOpen = false
                        menu.onPin(chip)
                    },
                )
            }
            // 空标签候选（裸数字按钮）不许给「隐藏」项：黑名单按标签记，
            // 空标签写不进去 ⇒ 点了什么也不会发生（还会白扫一遍）。
            if (chip.label.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(menu.hideLabel) },
                    onClick = {
                        menuOpen = false
                        menu.onHide(chip)
                    },
                )
            }
        }
    }
}

/**
 * 常用区（右栏 LazyColumn 首项，2026-11-11）：小标题 + 置顶按钮全宽列 + 「快捷宏」小节。
 *
 * - 置顶：按当前屏实时文案画（硬规则见 [RailOptionRules.visiblePinnedOf]），屏上没有同值
 *   按钮的置顶项整条不出现；
 * - 快捷宏：玩家自定义的 era 指令集串，**跨屏常驻**、不依赖当前屏候选（
 *   [RailOptionRules.QuickMacro]）——点一枚 = 打出一整串并回车，引擎侧分段连发。
 *
 * 两段任一非空时调用方才渲染整区（空区不占一行）；两段各自有空就各自不出小标题。
 */
@Composable
internal fun PinnedRailSection(
    pinnedChips: List<ConsoleOption>,
    quickMacros: List<RailOptionRules.QuickMacro>,
    headerLabel: String,
    quickMacroHeader: String,
    metrics: RailMetrics,
    enabled: Boolean,
    menu: RailChipMenuSpec?,
    onOption: (String) -> Unit,
    onQuickMacro: (RailOptionRules.QuickMacro) -> Unit,
) {
    if (pinnedChips.isNotEmpty()) {
        Text(
            text = headerLabel,
            color = EratwInk.textDim(),
            fontSize = metrics.labelTextSize,
            maxLines = 1,
            modifier = Modifier.padding(start = 2.dp, bottom = 3.dp),
        )
        pinnedChips.forEach { chip ->
            RailChipWithMenu(
                chip = chip,
                metrics = metrics,
                enabled = enabled,
                menu = menu,
                // 常用区是整宽单列，一枚就占满一行。
                perRow = 1,
                onOption = onOption,
                modifier = Modifier.fillMaxWidth().padding(bottom = RAIL_ROW_SPACING),
            )
        }
    }
    if (quickMacros.isNotEmpty()) {
        // 宏按钮的视觉/交互只有一份实现（QuickMacroUi.kt）：横屏这里给整宽单列 +
        // 右栏档位几何，竖屏指令盘给设计稿 token + N 列网格 —— 两套壳不各写一套。
        QuickMacroSection(
            header = quickMacroHeader,
            macros = quickMacros,
            columns = 1,
            enabled = enabled,
            // 真机侧的适配层：把档位几何 + 右栏配色喂给可复用件（uipreview 预览口直接用基本量）。
            style = railQuickMacroStyle(
                labelTextSize = metrics.labelTextSize,
                buttonHeight = metrics.buttonHeight,
                containerColor = Color(railContainerArgb(null)),
                contentColor = Color(railContentArgb(null)),
            ),
            onQuickMacro = onQuickMacro,
            // 置顶区在上面时留一道呼吸；只有宏没有置顶时顶格（不凭空多一条空白）。
            topPadding = if (pinnedChips.isEmpty()) 0.dp else 6.dp,
            modifier = Modifier.fillMaxWidth().padding(bottom = RAIL_ROW_SPACING),
        )
    }
}

/**
 * 右栏的一行。摆法由 [RailLayoutRow] 的两个开关决定（[railLayoutOf] 按档折算）：
 * 调色板行画密集色格；普通行在均分（weight）/定宽（stretch=false）与横滑（scrollable）
 * 之间取一。每行枚数 [perRow] 只在**定宽**与**横滑定宽**两处进宽度公式。
 */
@Composable
private fun OptionRailRow(
    row: RailLayoutRow,
    metrics: RailMetrics,
    perRow: Int,
    enabled: Boolean,
    menu: RailChipMenuSpec?,
    onOption: (String) -> Unit,
) {
    if (row.paletteColumns != null) {
        PaletteChipRow(
            row = row,
            metrics = metrics,
            enabled = enabled,
            onOption = onOption,
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }
    val scroll = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (row.scrollable) Modifier.horizontalScroll(scroll) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(RAIL_ROW_SPACING),
    ) {
        row.chips.forEach { chip ->
            val chipModifier = when {
                row.scrollable -> Modifier.width(railButtonWidth(metrics.railWidth, perRow))
                row.stretch -> Modifier.weight(1f)
                else -> Modifier.width(railButtonWidth(metrics.railWidth, perRow))
            }
            RailChipWithMenu(
                chip = chip,
                metrics = metrics,
                enabled = enabled,
                menu = menu,
                perRow = perRow,
                onOption = onOption,
                modifier = chipModifier,
            )
        }
    }
}

/**
 * 设置页「选项按钮大小」用的实物预览：照右栏的同一条绘制通路画一行示例按钮，
 * 几何由 [railMetricsOf] 给出 ⇒ 预览与游戏里的右栏同源，不会各画一份后走形。
 *
 * 三枚示例按「一行三枚」的固定宽排（与 [railButtonWidth] 同源），
 * 整条可横向滑动：特大档的栏宽会超过设置卡片，裁掉就看不出真实大小了。
 */
@Composable
internal fun RailSizePreview(
    metrics: RailMetrics,
    labels: List<Pair<String, Int>>,
    modifier: Modifier = Modifier,
) {
    val buttonWidth = railButtonWidth(metrics.railWidth)
    val scroll = rememberScrollState()
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(RAIL_ROW_SPACING),
    ) {
        // 序号一位/两位/五位各给一枚：一眼看出角标让位与标题截断在不同档位下的实际效果。
        labels.forEach { (label, ordinal) ->
            OptionChipButton(
                spec = OptionChipSpec(label, ordinal, null),
                metrics = metrics,
                modifier = Modifier.width(buttonWidth),
                onClick = {},
            )
        }
    }
}

/**
 * 设置页「右栏布局」的实物预览：吃的就是右栏那一条绘制通路（[railLayoutOf] 折行 +
 * [OptionRailRow] 绘制）⇒ 滑到哪一档，屏上就是那一档的真摆法，不必回游戏试。
 *
 * 示例候选排成「一行 4 枚 + 一行 2 枚」是**故意的**：三档只在某一行的枚数**超过**每行枚数
 * 时才分叉 —— 枚数不超时横滑不触发、竖列与横滑同形，行满时定宽又与 `weight(1f)` 等分同宽
 * （[railButtonWidth] 的定义就是那个等分结果）。2026-11-11 玩家问「三档是不是没接进去」，
 * 撞的就是这个几何重合，所以预览示例必须踩在分叉点上，否则三档画出来一个样。
 *
 * 栏宽按卡片可用宽夹一遍（[railMetricsFitting]，与真机右栏同一函数）：特大档 300dp
 * 会顶出窄卡片，夹完看到的就是真机上实际拿到的宽度，不是名义宽度。
 */
@Composable
internal fun RailLayoutPreview(
    metrics: RailMetrics,
    mode: UiPrefs.RailLayoutMode,
    perRow: Int,
    labels: List<Pair<String, Int>>,
    modifier: Modifier = Modifier,
) {
    val chips = remember(labels) { railPreviewChips(labels) }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val shown = railMetricsFitting(metrics, maxWidth)
        Column(
            modifier = Modifier.width(shown.railWidth),
            verticalArrangement = Arrangement.spacedBy(RAIL_ROW_SPACING),
        ) {
            railLayoutOf(chips, mode, perRow).forEach { row ->
                OptionRailRow(
                    row = row,
                    metrics = shown,
                    perRow = perRow,
                    enabled = true,
                    menu = null,
                    onOption = { },
                )
            }
        }
    }
}

/**
 * 预览用的假候选：前 [RAIL_PREVIEW_FIRST_LINE] 枚算一条游戏显示行，其余算第二条。
 *
 * 纯函数、无 Compose 依赖，`RailLayoutPreviewGateTest` 用它钉「三档的预览必须两两不同形」
 * —— 这条判据一破，设置页就退回「选了看不出差别」的老问题。
 */
internal fun railPreviewChips(labels: List<Pair<String, Int>>): List<ConsoleOption> =
    labels.mapIndexed { index, (label, ordinal) ->
        ConsoleOption(
            value = ordinal.toLong(),
            label = label,
            origin = OptionOrigin.HTML,
            ordinal = ordinal,
            lineSerial = if (index < RAIL_PREVIEW_FIRST_LINE) 10L else 20L,
        )
    }

/** 预览第一条游戏显示行上的枚数：必须超过缺省每行枚数 3，见 [RailLayoutPreview]。 */
internal const val RAIL_PREVIEW_FIRST_LINE: Int = 4

/**
 * 选项栏底部「继续」脚钮是否出现 —— 只在 WAIT 系页面（`PRINTW` / `PRINTFORMW` /
 * `WAIT` / `WAITANYKEY`）出现。
 *
 * 抽成 internal 纯函数便于 JVM 单测覆盖（同 `ShellUiContinueButtonTest` 的先例）：
 * 这条判据是 2026-10-29 玩家反馈
 * 「钓鱼列表最下面没有可点的退出键」的修复点，删掉它就会退回「只能手输」。
 */
internal fun showContinueButton(awaitingAnyKey: Boolean): Boolean = awaitingAnyKey

/**
 * 失败屏「重试已经试过一回还是失败」那句提示的原话（判据见 [failureActions]）。
 *
 * 中文兼容口（照 UpdateNotifyCopyTest 的口径：兼容口走的必须是中文那一档的表）——
 * failureActions 是无 Context 的纯函数，且 ShellUiFailureActionsTest 按此名引用，值不变。
 */
internal val REPEATED_FAILURE_NOTE = PortraitShellCopy.ZH.repeatedFailureNote

/**
 * 失败屏这一屏该给哪几枚出口（[FailureOverlay] 的唯一判据来源）。
 *
 * @param canRetry 「重试」= 拆会话重新装载
 * @param canRetryCompat 「少占内存再试」（「内存不够」两族都亮）
 * @param canBackToTitle 「回到标题」（宿主认可能复活时才亮）
 * @param canExitApp 「结束应用」= 把屏上那句自救指引变成一颗按钮
 * @param exitIsRestart 这颗按钮按下去是**重启应用**（换干净进程）还是只结束（见 [failureActions]）
 * @param note 额外说明行；null = 不占屏
 */
internal class FailureActions(
    val canRetry: Boolean,
    val canRetryCompat: Boolean,
    val canBackToTitle: Boolean,
    val canExitApp: Boolean,
    val exitIsRestart: Boolean,
    val note: String?,
)

/**
 * 失败屏出口判据 —— 2026-10-30 玩家反馈「点过重试，但是重复报错了」的修复契约。
 *
 * ## 现象与根因
 *
 * 失败屏上唯一恒亮的是「重试」，而它走的正是刚刚失败的那同一条路：
 * - **重试又失败**（入参 [repeated] = 玩家刚在失败屏上按过「重试」，由 `MainActivity` 记账）：
 *   装载/开局失败 → 点重试 → 新宿主在同一条路上再撞一次。旧版这里除了再点一次没有别的
 *   事可做，玩家看到的就是「报错 → 重试 → 又报同一个错」的圈。判据取「按过重试」这个
 *   事实，**不取失败文案逐字相同** —— 真 OOM 那句里嵌着每次都不一样的字节数与实测 MiB
 *   读数，比字面等于永远判不出重复。
 * - **「重启停止」屏**（`MainActivity.renderRestartStuck`）：旧版那句文案让玩家
 *   「结束本应用进程后重开」，可这一屏的按钮里**没有**结束应用、只有「重试」——而它等的
 *   就是那个不肯让出堆的旧会话，再点一次还是等满 `MainActivity.RESTART_HARD_WAIT_MS`。
 *   指引与出口分家，等于没指引。
 * - **「上一局的内存还没释放」屏**（`GameHost.staleSessionHeap`，2026-10-31 真机
 *   「返回键退出再进 ⇒ 每次重试都进不去」）：同一句指引、同一个缺口，但它比「重启停止」
 *   更硬 —— 那 184 MiB 是**活对象**（失败屏静置 30 s、`Heap Alloc` 恒定不变），本进程内
 *   再重试多少次都不会自己消失，只有换进程一条路。所以这一屏不等 `repeated`：
 *   **第一次上屏就把出口点亮**，并且那颗出口是「重启应用」（杀进程后自己拉回来），
 *   不是让玩家自己去桌面找图标（[exitIsRestart]）。
 *
 * ## 判据
 *
 * 「结束应用」只在**再点重试也不会变**的这两屏（外加第一次就无解的旧会话屏）点亮；
 * 其余按钮一枚都不因此消失 —— 玩家可能刚腾出存储、可能刚杀掉后台别的应用，那些只有
 * 他自己知道，把「重试」收走就是替他把活路堵上。
 *
 * 抽成 internal 纯函数便于 JVM 单测覆盖（同 [showContinueButton] 的先例）。
 */
internal fun failureActions(
    repeated: Boolean,
    restartStuck: Boolean,
    canBackToTitle: Boolean,
    canRetryCompat: Boolean,
    staleSession: Boolean = false,
): FailureActions = FailureActions(
    canRetry = true,
    canRetryCompat = canRetryCompat,
    canBackToTitle = canBackToTitle,
    // 旧会话那 184 MiB 是活对象，本进程内重试只会再撞同一张屏 ⇒ 第一次就给出口，不等 repeated。
    canExitApp = repeated || restartStuck || staleSession,
    // 只有它的出路是「换一个干净进程」，所以那颗按钮写成「重启应用」并真的拉回来；
    // 「重启停止」虽然也要退，但它的成因是旧会话不肯让出堆（重试还有意义），保持「结束应用」。
    exitIsRestart = staleSession,
    note = if (repeated) REPEATED_FAILURE_NOTE else null,
)

/**
 * 「内存不够」这一类失败要不要**先把装载降到省内存档再试一次**，而不是直接把玩家留在
 * 失败屏上（`MainActivity.renderFailureIfNeeded` 的唯一判据）。
 *
 * ## 为什么这一刀归屏自己判
 *
 * 「少占内存再试」这颗按钮 2026-10-28 就在失败屏上了，缺省档失败 → 玩家按它 → 省内存档
 * （串行 meta + 逢段必收）确实装得下 —— 但**这一步是让玩家替我们做诊断**。玩家面看到的是：
 * 一张写着「请用 ≥6 GB RAM 机型」的屏，和两颗名字他不知道什么意思的按钮。同批反馈里
 * 「点过重试，但是重复报错了」「你们试试兼容模式，按理说不应该呀」两句正好是这件事的两头：
 * 一句说明他会按重试、不会按省内存档，一句说明那是别人教了才试的。
 *
 * ## 只有**乙**族才自动降档（2026-11 真机「闪退、什么都没看到」的修复点）
 *
 * [HeapFailureStage] 把「内存不够」分成两族，差别是**装载到底开始了没有**：
 * - [HeapFailureStage.LOAD_OOM]（乙）：预检放行了，装载/装配真撞了 OOM，实际峰值比估算高
 *   ⇒ 换档确实有救，自动降一档的代价只是「多等一次装载」。
 * - [HeapFailureStage.PREFLIGHT_REJECTED]（甲）：静态估算就判「上限 < 需求」，装载一个字节
 *   都没开始。这里自动再试一次＝明知装不下还硬试：省内存档靠绕开同一道闸才起得来，装到
 *   一半 OOM，进程随后被系统随机一刀 —— 真机 vivo V2199A 实测玩家**一张画面都没看到**，
 *   致命 OOM 落在性能 SDK 线程和一次 dumpsys 上。所以甲族必须**停在失败屏**，把这一次
 *   尝试留给玩家的知情选择（按钮仍亮，屏上明说「也可能还是装不下」）。
 *
 * ## 另外两条死圈闸
 *
 * - [compatInUse]：已经在省内存档了就没得更降 —— 兼容档再失败时必须上屏。
 * - [autoRetried]：一次会话只自动降这一回。pump 每帧都会调 [renderFailureIfNeeded]，
 *   没有这一枚闩锁就会「失败 → 自动降档 → 又失败 → …」原地转圈，正是上一刀
 *   （[failureActions]）拆掉的那种圈。
 */
internal fun shouldAutoRetryCompat(
    heapFailure: HeapFailureStage,
    compatInUse: Boolean,
    autoRetried: Boolean,
): Boolean = heapFailure == HeapFailureStage.LOAD_OOM && !compatInUse && !autoRetried

/**
 * 选项栏底部的「继续」脚钮 —— WAIT 系页面的显式推进键。
 *
 * 原版这类页面（`PRINTW` / `PRINTFORMW` / `WAIT` / `WAITANYKEY`）**不在屏上印任何 `[N]`**，
 * 推进方式是「点画面空白」或敲任意键（`MainWindow.cs:806-823`）。触摸端既没有回车键，
 * 「点空白也能继续」也没有任何视觉暗示，玩家就会以为页面没有退出键
 * （2026-10-29 玩家反馈：钓鱼列表页最下面没有可点的退出键，只能自己手输）。
 *
 * 点它 = 提交一条**空文本**（`mesSkip = false`），与原版左键点空白走的是同一条路
 * （`BlankTapPolicy` 的 `PressEnterKey(mesSkip: false, inputsByMouse: true)`）：
 * WAIT 系只消费一条提交、不解释文本（`EmueraConsole.cs:1443-1448`），所以空串安全。
 * 它**不是** `[N]` 选项，不进 `chips`、也不参与世代判定 —— 那条路径留给真按钮。
 */
@Composable
private fun ContinueButton(metrics: RailMetrics, enabled: Boolean, onClick: () -> Unit) {
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    Button(
        onClick = onClick,
        enabled = enabled,
        // 与选项按钮同一套样式（形状/配色/内边距共用，高度与字号随档位走），整栏观感统一。
        shape = RAIL_BUTTON_SHAPE,
        colors = railButtonColors(),
        contentPadding = RAIL_BUTTON_CONTENT_PADDING,
        // 底部让出 16dp：`InputKnob`（52×14dp，贴 Box 右下）叠在整栏之上，
        // 不让开的话脚钮右下角会被抓手压住，点下去变成「开输入栏」。
        // 顶部间距与 LazyColumn 的行距（RAIL_ROW_SPACING）对齐，收尾不留断层。
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = RAIL_ROW_SPACING, bottom = 16.dp)
            .height(metrics.buttonHeight)
            .semantics { contentDescription = copy.continueButtonA11y },
    ) {
        Text(copy.continueButton, fontSize = metrics.labelTextSize, maxLines = 1)
    }
}

/**
 * 深色主题（与游戏黑底同调；Material3 只服务壳层）。
 *
 * 色值全部转引 [EratwInk]：设置页、壳层浮层与各类弹窗共用同一份墨色，改一处不会让另一处分叉。
 * `primary` 比 [EratwInk.accent] 暗一档是有意的 —— Material3 拿它当开关轨道与焦点环，
 * 用亮绿会把整屏的控件点亮，这里要的是压住的绿。
 *
 * 2026-11-26 补齐语义角色：此前只给了 primary / background / surface / onX 四个位，其余角色
 * （surfaceContainer、outline、onSurfaceVariant、error…）全靠 Material 默认深色值，于是
 * `Switch` 轨道、`TextField` 边框、`HorizontalDivider` 这些「我们没写样式的控件」会各自
 * 露出默认的蓝灰，和壳层墨色对不上。现在按 Material 3 的 surface 层级把它们全部对齐到
 * [EratwInk]，壳层里凡是没显式写颜色的控件也落在同一套墨色里。
 */
@Composable
fun EratwTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = EratwInk.accentMid(),
            onPrimary = EratwInk.text(),
            primaryContainer = EratwInk.primaryButton(),
            onPrimaryContainer = EratwInk.text(),
            secondary = EratwInk.accent(),
            onSecondary = EratwInk.background(),
            background = EratwInk.background(),
            onBackground = EratwInk.text(),
            surface = EratwInk.panel(),
            onSurface = EratwInk.text(),
            surfaceVariant = EratwInk.panelAlt(),
            onSurfaceVariant = EratwInk.textDim(),
            surfaceContainerLowest = EratwInk.background(),
            surfaceContainerLow = EratwInk.panelAlt(),
            surfaceContainer = EratwInk.panel(),
            surfaceContainerHigh = EratwInk.raised(),
            surfaceContainerHighest = EratwInk.raised(),
            outline = EratwInk.border(),
            outlineVariant = EratwInk.hairline(),
            error = EratwInk.danger(),
            onError = EratwInk.background(),
            errorContainer = EratwInk.danger(),
            onErrorContainer = EratwInk.text(),
            inverseSurface = EratwInk.text(),
            inverseOnSurface = EratwInk.background(),
        ),
        content = content,
    )
}

/**
 * 游戏壳：画面（AndroidView）+ 可收起的右侧选项栏 + 自动隐藏输入条 + 设置入口。
 *
 * 分区布局（2026-10-22 真机收口结论）：控制台在上、底栏在下**各占一块**；
 * `WindowInsets.safeDrawing.exclude(ime)` 处理刘海/挖孔（本机左侧有 82px 黑边）。
 * 输入条是底部覆盖层（2026-11-11 输入法慢弹根因）：只在展开时覆盖正文底边，
 * 键盘 inset 只抬输入条自身，不进游戏列的测量 —— 否则 IME 动画会逐帧整屏重排。
 *
 * 2026-10-23 二次优化（负责人反馈）：
 * - 输入条默认隐藏，底部留小凸边；上滑/点凸边展开，提交或静置后自动收起（正文高度随之变化）；
 * - 右侧选项栏可收起，设置旁螺旋图标点击旋转 + 滑出/滑入；
 * - 行内 HTML 选项不再画白描边（渲染侧 `CanvasConsoleView` 同步去掉）。
 *
 * [onInputChanged] 在输入框文本每次变化时回调（键入、±、宏预填），把框内文本镜像到
 * 核心层的 `Window.TextBox`：原版这两者是同一个 `RichTextBox`（`MainWindow.cs:210`），
 * 脚本靠 `GETTEXTBOX` 读它（`FunctionMethodCreator.cs:8351-8354`）。
 */
@Composable
fun EratwShell(
    consoleView: CanvasConsoleView,
    state: ShellState,
    onSettings: () -> Unit,
    /** 返回 true = 宿主已接手（入队或轮询屏的文本框+回车事件）；false = 无去处，壳层保持输入条。 */
    onSubmit: (String) -> Boolean,
    onOption: (String) -> Unit,
    onMacroGroup: () -> Unit,
    onRetry: () -> Unit = {},
    onRetryCompat: () -> Unit = {},
    onBackToTitle: () -> Unit = {},
    onExitApp: () -> Unit = {},
    onCopyReport: () -> Unit = {},
    onShareReport: () -> Unit = {},
    onCopyDirtyReport: () -> Unit = {},
    onShareDirtyReport: () -> Unit = {},
    onRailToggle: () -> Unit = {},
    onOrientationLock: () -> Unit = {},
    onInputChanged: (String) -> Unit = {},
    /**
     * 右栏长按菜单三动作（2026-11-11 自定义过滤 + 常用置顶）：置顶 / 取消置顶 / 从右栏隐藏。
     * 宿主（MainActivity）负责落 `UiPrefs` 并同步 [ShellState]；缺省空实现 = 菜单照弹、
     * 动作无副作用（纯展示调用方才走缺省，游戏壳总是传真动作）。
     */
    onPinOption: (ConsoleOption) -> Unit = {},
    onUnpinOption: (ConsoleOption) -> Unit = {},
    onHideOption: (ConsoleOption) -> Unit = {},
    /**
     * 点一枚快捷宏（真源 [ShellState.quickMacros]）。宿主负责把它当**键盘输入**提交：
     * `GameHost.submit(macro.content)`（= 原版「打出一整串 + 回车」，`changedByMouse: false`），
     * 引擎侧按指令集语义分段连推。**不要**在这里预切分或预剥 `\e`。
     */
    onQuickMacro: (RailOptionRules.QuickMacro) -> Unit = {},
    /**
     * 竖屏三区壳开关（竖屏设计稿 §6 方向策略；调用侧 = MainActivity 按方向偏好在
     * 装配期定死，本 Activity 实例存续期内不翻转——旋转不重建，逻辑列宽构造期定死，
     * §5.2）。false（缺省）= 横屏路径，与本函数在 main 上的现状**逐字节同一条路**。
     */
    isPortrait: Boolean = false,
    /**
     * 竖屏 HUD 的屏行尾窗快照（serial to 行文本，显示序；设计稿 §3 数据来源一览
     * 「屏行快照 LineBufferConsoleSink.lines()」）。只在 [isPortrait] = true 时被读
     * （竖屏分支 250ms 轮询）；缺省空表 = 横屏零开销。
     */
    portraitLinesProvider: () -> List<Pair<Long, String>> = { emptyList() },
    /**
     * 混合覆盖层一帧状态（HYBRID-UI-1 W2）。缺省 OFF = 覆盖层节点一次都不建（关态零开销）。
     *
     * 一帧一换，调用侧（MainActivity.pump）用 mutableStateOf 包住；本函数只负责把它叠到画布
     * 之上，**不做脏检测、不碰提取**——那些全在 HybridRenderController 里（契约 R1/R3）。
     */
    hybridOverlayState: HybridOverlayState = HybridOverlayState.OFF,
    /**
     * 覆盖层内按钮的统一点击出口（契约 R2：收敛到 GameHost.submitButton；壳层只转发）。
     * 缺省空实现 = 纯展示调用方才走缺省，游戏壳总是传真动作。
     */
    onHybridSubmit: (String) -> Unit = {},
) {
    // 文案表：语言由壳层一次取好（照 UpdateUi.copyFor 的口径），子件不再各判语言。
    val shellCopy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    // 输入条静置自动收起：任一键入都会重置计时（用户还在打就不收）。
    // **有焦点时永不自动收**：中文输入法组合态（拼音候选未上屏）不会改 state.input，
    // 只看文本变化会把“正在选词”误判成“静置”。失焦后才重新开始计时；
    // 15s 而不是旧 5s —— 真人看屏/选候选的停顿很容易超过 5s。
    LaunchedEffect(state.inputVisible, state.input, state.inputFocused) {
        if (!state.inputVisible || state.inputFocused) return@LaunchedEffect
        delay(15_000)
        if (!state.inputFocused) {
            state.inputVisible = false
            state.inputFocused = false
        }
    }

    // 任何收起路径（点画面、抓手、自动静置、提交成功）都顺手清焦点/收键盘；
    // 只靠 AnimatedVisibility 移除输入框，个别输入法会把软键盘留在屏上。
    val shellKeyboard = LocalSoftwareKeyboardController.current
    val shellFocus = LocalFocusManager.current
    LaunchedEffect(state.inputVisible) {
        if (!state.inputVisible) {
            state.inputFocused = false
            shellFocus.clearFocus()
            shellKeyboard?.hide()
        }
    }

    // 游戏画布底与页面底同色（纯黑）：留一条亮边就会在窄屏上看出「框」。
    Box(modifier = Modifier.fillMaxSize().background(EratwInk.consoleBg())) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(EratwInk.consoleBg())
                // 键盘/输入条不得改游戏列的测量尺寸：safeDrawing 含 IME，键盘每帧动画都会
                // 缩短 AndroidView ⇒ ConsoleFeed.updateLayout(force) 整屏重展平/重绘。
                // 实际 IME 抬升只作用于底部输入条覆盖层（见下方 AnimatedVisibility）。
                .windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime)),
        ) {
            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val areaWidth = maxWidth
                val shellContext = LocalContext.current
                // 每次重组都读一遍偏好（UiPrefs 本来就不缓存、一次 XML 快照微秒级）：
                // 这样在设置页改完「底边抓手位置」返回游戏就立刻生效，不必重启。
                val knobFraction = UiPrefs.inputKnobFraction(shellContext)
                // 右栏几何按当前大小档算（设置页「选项按钮大小」；MainActivity 在
                // onCreate/onResume 把偏好镜像到 state.railButtonSize，所以改完回游戏就是新尺寸）。
                // 再叠两刀自适应：按这块画布的**实际可用宽**夹栏宽（窄画布上「特大」不许盖住正文），
                // 按**系统字体缩放**放开按钮高与角标让位（字号是 sp、尺寸是 dp，不调和就会裁字）。
                val railMetrics = railMetricsForFontScale(
                    railMetricsFitting(railMetricsOf(state.railButtonSize), areaWidth),
                    LocalDensity.current.fontScale,
                )
                // 画布始终占满整宽：右栏是叠在画布之上的浮层（见下方 rail 的 align(TopEnd)）。
                // 2026-10-29 撤回「按栏宽给画布留右内距」：预留会把游戏窗口整块压窄（真机读数
                // 232dp 栏可见时画布只剩 86 列），画面左移、选项一多更容易换行错位——缩画布救不了
                // 栏压内容，只是把排版问题换成「界面变小」。栏要不要挡，交给玩家用螺旋图标收起。
                if (isPortrait) {
                    // 竖屏三区壳（竖屏设计稿 §3）：HUD + 正文槽 + 指令盘的编排全在
                    // PortraitShellContent；输入条/抓手/宏条/覆盖层在本函数的公共段，
                    // 横竖屏共用（§4.4/§4.5）。横屏路径不进本分支。
                    PortraitShellContent(
                        consoleView = consoleView,
                        state = state,
                        linesProvider = portraitLinesProvider,
                        contentWidth = areaWidth,
                        contentMaxHeight = maxHeight,
                        onSettings = onSettings,
                        onOption = onOption,
                        onQuickMacro = onQuickMacro,
                        onInputChanged = onInputChanged,
                        hybridOverlayState = hybridOverlayState,
                        onHybridSubmit = onHybridSubmit,
                    )
                } else {
                    // 横屏：画布与覆盖层同尺寸同坐标叠一层（覆盖层按坐标桥自己摆槽位）。Box 只
                    // 包画布这一块，输入条/抽屉都在外层公共段，覆盖层不会挡住它们；装配口径
                    // （尺寸 / 关态短路）唯一真值源是 HybridOverlaySlot，壳层不再自己判 enabled。
                    Box(modifier = Modifier.fillMaxSize()) {
                        AndroidView(
                            factory = { consoleView },
                            modifier = Modifier.fillMaxSize(),
                        )
                        HybridOverlaySlot(
                            state = hybridOverlayState,
                            onHybridSubmit = onHybridSubmit,
                        )
                    }
                }

                // 「点屏幕别处收起输入栏」不再用 Compose 全屏遮罩：那层会把 down 事件一起吃掉，
                // 控制台的触摸监听（MainActivity.attachGestures）收不到滑动 ⇒ 上滑看历史失效（2026-10-24 负责人实测）。
                // 改由控制台 onSingleTapUp 判 shell.inputVisible（见 MainActivity.attachGestures）。

                // 右上角浮层与右 rail 只属横屏（竖屏设计稿 §3「职责转移」：候选按钮从右侧
                // 浮栏改为底部指令盘，竖屏由 PortraitHud 自带 键/盘/设 三钮）。
                if (!isPortrait) {
                    // 右上角：方向锁（锁当前屏幕方向）+ 输入开关（键盘图标）+ 螺旋图标（选项栏开关）+ 设置。
                    Row(
                        modifier = Modifier.align(Alignment.TopEnd).padding(end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OrientationLockToggle(
                            locked = state.orientationLocked,
                            onClick = onOrientationLock,
                        )
                        SkipToggle(active = state.skipping, onClick = { state.skipping = !state.skipping })
                        InputToggle(active = state.inputVisible, onClick = { state.inputVisible = true })
                        SpiralToggle(
                            expanded = state.railVisible,
                            onClick = onRailToggle,
                        )
                        SettingsGearButton(onClick = onSettings)
                    }

                    // 右侧选项栏：可收起；收起时整栏平移出屏幕右沿（BoxScope 里用 offset 动画，
                    // 避免 ColumnScope.AnimatedVisibility 扩展在 Box 里取不到隐式接收者）。
                    // 闪烁收口（2026-10-24）：滑入/滑出**只跟用户的 railVisible 开关**。
                    // 原来条件里还带了 `chips.isNotEmpty()`，而 chips 每 250ms 由选项扫描刷新，
                    // 游戏待机时脚本周期重绘会让扫描结果在「有/无」之间抖动 ⇒ 整排按钮来回滑，
                    // 玩家看到的就是「待机也会隔一会儿闪一下」（负责人实测反馈）。
                    //
                    // 收起位移（2026-10-26）：旧值写死 168dp，而双列宽 196dp ⇒ 左侧一列仍露在
                    // 屏内（真机反馈「收起后还能看到最左边一排」）。现在位移由 [railCollapseOffset]
                    // 一处算（栏宽 + 右留白 + 余量）；隐藏时按钮 enabled=false，不接收点击/读屏焦点。
                    val railOffset by animateDpAsState(
                        targetValue = if (state.railVisible) 0.dp else railCollapseOffset(railMetrics.railWidth),
                        animationSpec = ShellMotion.content(),
                    )

                    // 布局三模式（2026-11-11）：游戏行分组与调色板密集行三档都一样，普通段的
                    // 摆法由 state.railLayout 折算进 rows（纯函数 railLayoutOf，几何测试钉契约）。
                    // Missing options were an extraction bug, not a row-overflow bug: do not
                    // hide extraction failures by wrapping rows.
                    val railRows = remember(state.chips, state.railLayout, state.railChipsPerRow) {
                        railLayoutOf(state.chips, state.railLayout, state.railChipsPerRow)
                    }
                    // 常用区（置顶 + 快捷宏）：置顶走硬规则 = 当前屏上有同值按钮才显示、
                    // 标签用实时文案（RailOptionRules.visiblePinnedOf）；快捷宏是玩家自写的
                    // 指令集串，跨屏常驻、不看当前屏候选。
                    val visiblePinned = remember(state.chips, state.railPinned) {
                        RailOptionRules.visiblePinnedOf(state.railPinned, state.chips)
                    }
                    val quickMacros = state.quickMacros
                    // 长按菜单动作集：置顶对全部非色块候选亮（pinMenuMaskOf），与设置页
                    // 历史候选的「带编号指令」判据（pinnableMaskOf）分开 —— 否则无编号按钮
                    // 的菜单里只剩「从右栏隐藏」，看着像置顶入口被过滤项挤掉了。
                    val chipMenu = RailChipMenuSpec(
                        pinnedValues = state.railPinned.toSet(),
                        pinnableChips = remember(state.chips) {
                            val mask = RailOptionRules.pinMenuMaskOf(state.chips)
                            state.chips.filterIndexed { i, _ -> mask[i] }.toSet()
                        },
                        pinLabel = shellCopy.railChipMenuPin,
                        unpinLabel = shellCopy.railChipMenuUnpin,
                        hideLabel = shellCopy.railChipMenuHide,
                        onPin = onPinOption,
                        onUnpin = onUnpinOption,
                        onHide = onHideOption,
                    )
                    val commonSectionFirst = visiblePinned.isNotEmpty() || quickMacros.isNotEmpty()
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = railOffset)
                            .padding(top = 44.dp, end = RAIL_END_PADDING)
                            .width(railMetrics.railWidth)
                            .fillMaxHeight(),
                    ) {
                        if (state.chips.size > 10 || state.railHiddenCount > 0) {
                            Text(
                                text = if (state.railHiddenCount > 0) {
                                    shellCopy.fill(
                                        shellCopy.railHiddenCountFormat,
                                        state.chips.size,
                                        state.railHiddenCount,
                                    )
                                } else {
                                    shellCopy.fill(shellCopy.railCountFormat, state.chips.size)
                                },
                                color = EratwInk.textDim(),
                                fontSize = railMetrics.labelTextSize,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 2.dp, bottom = 3.dp),
                            )
                        }
                        // 空态占位：chips 空且常用区也空时，右栏是零内容的透明浮层 ——
                        // 玩家收起再展开会以为「点了没反应」。竖盘早有同语义的 trayEmptyLine
                        // 占位（收起态不隐藏整个盘），横栏对齐同一体验。
                        if (railRows.isEmpty() && !commonSectionFirst) {
                            Text(
                                text = shellCopy.trayEmptyLine,
                                color = EratwInk.textDim(),
                                fontSize = railMetrics.labelTextSize,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 3.dp),
                            )
                        }
                        LazyColumn(
                            // weight(1f) 而不是 fillMaxSize()：底部要留出「继续」脚钮的位置
                            // （fillMaxSize 会把整栏高度吃光，脚钮被顶到栏外看不见）。
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(RAIL_ROW_SPACING),
                            // 28dp 底距沿用旧值：最后一行按钮要避开底边抓手（52×14dp）。
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
                        ) {
                            items(
                                count = railRows.size + if (commonSectionFirst) 1 else 0,
                                // 稳定 key（2026-11-11 复查）：常用区随「屏上是否有置顶项」出现/消失，
                                // 下标会整体位移；没有 key 时 LazyColumn 按槽位复用，行内
                                // `rememberScrollState` 的横滑偏移与已展开的长按菜单会跟着错位到
                                // 另一条游戏行上（「置顶/隐藏」作用到错的选项）。
                                key = { i ->
                                    if (commonSectionFirst && i == 0) {
                                        "common"
                                    } else {
                                        "row-${i - if (commonSectionFirst) 1 else 0}"
                                    }
                                },
                            ) { i ->
                                if (commonSectionFirst && i == 0) {
                                    PinnedRailSection(
                                        pinnedChips = visiblePinned,
                                        quickMacros = quickMacros,
                                        headerLabel = shellCopy.railPinnedHeader,
                                        quickMacroHeader = shellCopy.railQuickMacroHeader,
                                        metrics = railMetrics,
                                        enabled = state.railVisible,
                                        menu = chipMenu,
                                        onOption = onOption,
                                        onQuickMacro = onQuickMacro,
                                    )
                                } else {
                                    val row = railRows[i - if (commonSectionFirst) 1 else 0]
                                    OptionRailRow(
                                        row = row,
                                        metrics = railMetrics,
                                        perRow = state.railChipsPerRow,
                                        enabled = state.railVisible,
                                        menu = chipMenu,
                                        onOption = onOption,
                                    )
                                }
                            }
                        }
                        // WAIT 系页面（PRINTW / PRINTFORMW / WAIT）屏上没有任何 [N]：
                        // 常驻一枚「继续」脚钮在栏最底部（不随 LazyColumn 滚走），
                        // 见 [ContinueButton] 与原版「点画面」通道的对应关系。
                        if (showContinueButton(state.awaitingAnyKey)) {
                            ContinueButton(metrics = railMetrics, enabled = state.railVisible) { onSubmit("") }
                        }
                    }
                }

                // 底边小抓手：不是大黑条，就一枚圆角小突起（默认贴右、可左右拖）；
                // 点它或向上滑都弹出输入栏。
                if (!state.inputVisible) {
                    InputKnob(
                        fraction = knobFraction,
                        areaWidth = areaWidth,
                        onFractionChange = { },
                        onFractionCommit = {
                            UiPrefs.setInputKnobFraction(shellContext, knobFraction)
                        },
                        onOpen = { state.inputVisible = true },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = 1.dp),
                    )
                }
            }

            // 宏条只在输入条展开时显示（宏的用途就是预填输入框）。
            AnimatedVisibility(
                visible = state.inputVisible && state.macros.isNotEmpty(),
                enter = slideInVertically { it } + fadeIn(ShellMotion.quick()),
                exit = slideOutVertically { it } + fadeOut(ShellMotion.quickOut()),
            ) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(EratwInk.panelAlt())
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item {
                        TextButton(onClick = onMacroGroup) {
                            Text(
                                state.macroGroupLabel.ifEmpty { shellCopy.macroGroupFallback },
                                color = EratwInk.accent(),
                                style = ShellType.Caption,
                            )
                        }
                    }
                    items(state.macros) { macro ->
                        TextButton(onClick = {
                            // WIRE-5：当前等待请求 macroEnabled == false 时不预填
                            // （判据与 InputSession 同源：MacroKeys.prefillAllowed）。
                            if (MacroKeys.prefillAllowed(state.macroEnabled)) {
                                state.input = macro.content
                                onInputChanged(macro.content)
                            }
                        }) {
                            Text(macro.label, color = EratwInk.text(), style = ShellType.Caption)
                        }
                    }
                }
            }

        }

        // 输入条只保留展开态（拖动条 + 输入框）；收起后不再占屏幕底边一整条，
        // 改由右上角的键盘图标唤出（2026-10-23 负责人反馈：底部「上滑输入」黑条太大）。
        //
        // **覆盖层而不是 Column 子项**（2026-11-11 输入法慢弹根因）：旧实现把输入条放在
        // 游戏 Column 里，根又用 `safeDrawingPadding()`（`safeDrawing` 含 IME）⇒ 键盘
        // 每帧动画都改变 Column 可用高 ⇒ `CanvasConsoleView.resizeFeedScreen` +
        // `ConsoleFeed.updateLayout(force)` 对整屏快照重展平/重绘。一屏几十张内联图时，
        // UI 线程被这条链占满，输入法弹出被拖成「极其卡顿、缓慢」。现在游戏列只吃
        // 非 IME 的 safeDrawing，输入条自己是底部覆盖层，只按底部 safeDrawing（IME 与
        // 导航栏并集）抬起；键盘动画只测量输入条自身，不再碰整块 console。
        AnimatedVisibility(
            visible = state.inputVisible,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                    ),
                ),
            enter = ShellMotion.PanelEnter,
            exit = ShellMotion.PanelExit,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                InputGrabBar(onDragDown = {
                    state.inputVisible = false
                    state.inputFocused = false
                })
                InputBar(
                    state = state,
                    onSubmit = onSubmit,
                    onInputChanged = onInputChanged,
                )
            }
        }

        // 装载期覆盖层：进度条 + 明细（Compose 侧，不再只靠 console 文本）。
        if (state.loading) {
            LoadingOverlay(state)
        }
        // 失败覆盖层：原因 + 「回到标题」/「少占内存再试」（「内存不够」两族都亮）/「重试」，
        // 以及重试又失败时的「结束应用」（判据全在 failureActions）。
        state.failure?.let { message ->
            FailureOverlay(
                message = message,
                kind = state.failureKind,
                canBackToTitle = state.failureCanBackToTitle,
                canRetryCompat = state.failureCanRetryCompat,
                canExitApp = state.failureCanExitApp,
                exitIsRestart = state.failureExitIsRestart,
                note = state.failureNote,
                reportReady = state.failureReportReady,
                onRetry = onRetry,
                onRetryCompat = onRetryCompat,
                onBackToTitle = onBackToTitle,
                onExitApp = onExitApp,
                onCopyReport = onCopyReport,
                onShareReport = onShareReport,
            )
        }
        // 脏退出报告提示（Dialog 独立窗口，理由同上方的长按卡）：判据在 dirtyExitNoticeVisible。
        if (dirtyExitNoticeVisible(state.loading, state.failure, state.pendingDirtyExitReport)) {
            DirtyExitReportDialog(
                state = state,
                onCopy = onCopyDirtyReport,
                onShare = onShareDirtyReport,
            )
        }
        // 长按按钮提示卡（原版 PC hover ToolTip 的安卓替身）。
        // 必须用 Dialog 而不是 Box 叠层：控制台是 AndroidView，Compose 兄弟节点的
        // pointerInput 盖不住它，触摸会直接落到 View 上；Dialog 是独立窗口，能同时挡住
        // 触摸与返回键。
        state.tooltip?.let { raw -> ButtonTooltipOverlay(state, raw) }
    }
}

/**
 * 长按按钮的提示卡（原版 PC hover ToolTip 的安卓替身）。
 *
 * `title` 原文里的 `<br>` 换成换行（`EmueraConsole.cs:1909` 同口径）；点卡外/返回键关闭，
 * 长文案在卡内纵向滚动，不撑出屏幕。外壳走 [EratwDialogCard]，遮罩用轻档：提示卡不该把画面压死。
 */
@Composable
private fun ButtonTooltipOverlay(state: ShellState, raw: String) {
    val text = remember(raw) { raw.replace("<br>", "\n").replace("<BR>", "\n") }
    EratwDialogCard(
        onDismissRequest = { state.tooltip = null },
        scrim = EratwInk.scrimLight(),
        maxHeight = 420.dp,
    ) {
        EratwText(text)
        EratwText(
            text = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current)).tooltipDismissHint,
            tone = EratwTextTone.MUTED,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/**
 * 脏退出报告提示卡（2026-10-30）：上一轮静默死亡（被杀/闪退无异常）的冷启补报报告，
 * 给玩家「复制 / 分享」两颗实体按钮。
 *
 * **只在「在屏前死掉」时弹**：`RunWatch` 会把界面不可见后的回收写成一态 `background`，
 * 那一类冷启不落报告也不走到这张卡（否则玩家按 Home 离开、被系统清一次，之后每次打开都弹）。
 *
 * 为什么是 Dialog 且只此一屏：自动上报在大陆网络经常送不出去（`workers.dev` 被 DNS
 * 投毒），报告文件是玩家唯一送得出去的东西 —— 但它躺在应用私有目录里，没有这块卡
 * 玩家永远不会知道它存在。点「知道了」或卡外即关，不挡游戏。
 *
 * 卡片形态（2026-10-30 装机复看后改）：旧版正文直接浮在标题立绘上读不清 ⇒ 改真卡片底；
 * 固定 460dp 宽在竖屏溢出 ⇒ 92% 宽封顶 460dp + 超高可滚；「分享」是网络不通时唯一送得出去的路
 * ⇒ 升主按钮色、排在「复制」之前；报告文件名上屏，让玩家知道发出去的是哪一局、什么时候的。
 * 2026-11-04 起外壳与字形统一走 [EratwDialogCard] / [EratwText] / [EratwFilledButton]，
 * 与长按提示卡、补丁导入覆盖层同一套卡片语言，色值一律取 [EratwInk]。
 */
@Composable
private fun DirtyExitReportDialog(
    state: ShellState,
    onCopy: () -> Unit,
    onShare: () -> Unit,
) {
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    val report = state.pendingDirtyExitReport
    EratwDialogCard(
        onDismissRequest = { state.pendingDirtyExitReport = null },
        maxHeight = 480.dp,
    ) {
        EratwText(
            text = copy.dirtyExitTitle,
            tone = EratwTextTone.HEADLINE,
            colorOverride = EratwInk.warn(),
        )
        Spacer(Modifier.height(10.dp))
        EratwText(copy.dirtyExitBody1)
        Spacer(Modifier.height(6.dp))
        EratwText(
            text = copy.dirtyExitBody2,
            tone = EratwTextTone.NOTE,
        )
        // 报告身份行：文件名带生成时刻，玩家据此认「是哪一局、什么时候的」；
        // 只此一屏才读得到私有目录里的文件名。
        report?.let {
            Spacer(Modifier.height(10.dp))
            EratwText(it.name, tone = EratwTextTone.MUTED)
        }
        Spacer(Modifier.height(16.dp))
        EratwButtonRow {
            // 分享 = 主出路（系统分享面板不依赖本应用网络，大陆玩家真送得出去的只有它）
            // ⇒ 主按钮色与「回到标题」同款；复制 = 备用，退次级灰。
            EratwFilledButton(
                text = copy.shareReport,
                onClick = onShare,
                modifier = Modifier.weight(1f),
                container = EratwInk.shareButton(),
            )
            EratwFilledButton(
                text = copy.copyReport,
                onClick = onCopy,
                modifier = Modifier.weight(1f),
                container = EratwInk.border(),
            )
        }
        EratwQuietButton(text = copy.ackButton, onClick = { state.pendingDirtyExitReport = null })
    }
}

    /**
     * 右上角的输入开关（键盘图标）—— 取代原来占屏幕底边一整条的「上滑输入」黑条。
     *
     * 图标与 [SpiralToggle] 同一套线的语言：24dp 画布、2.2px 描边、灰（`0xFF8A8A8A`）。
     * 点一下把输入栏从底部滑出；输入栏自带的拖动条负责收起（失焦 15 秒静置也会自动收起）。
     */
    @Composable
    private fun InputToggle(active: Boolean, onClick: () -> Unit) {
        // 点击反馈走抽出来的「咔哒抖一下」（[ClickShakeState]），与方向锁同一份动效。
        val shake = rememberClickShake()
        val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
        ShellIconButton(
            label = if (active) copy.inputToggleExpanded else copy.inputToggleCollapsed,

            onClick = { shake.click(onClick) },
        ) {
            Canvas(modifier = Modifier.size(24.dp).rotate(shake.degrees)) {

                // 高亮（2026-10-25 主人反馈「点了没高亮」）：输入栏展开时图标转浅绿，
                // 与螺旋图标的「已展开」同色；之前只改了语义标签、颜色那行漏改。
                val gray = if (active) ShellIconTone.active else ShellIconTone.idle
                val stroke = 2.2f * density
                val left = size.width * 0.06f
                val top = size.height * 0.24f
                val right = size.width * 0.94f
                val bottom = size.height * 0.76f
                drawRoundRect(
                    color = gray,
                    topLeft = Offset(left, top),
                    size = Size(right - left, bottom - top),
                    cornerRadius = CornerRadius(3f * density, 3f * density),
                    style = Stroke(width = stroke),
                )
                val dotR = 1.6f * density
                for (row in 0 until 2) {
                    val y = top + (bottom - top) * (0.34f + row * 0.30f)
                    for (col in 0 until 4) {
                        val x = left + (right - left) * (0.18f + col * 0.22f)
                        drawCircle(color = gray, radius = dotR, center = Offset(x, y))
                    }
                }
            }
        }
    }

    /**
     * 右上角的跳过开关（快进双箭头）—— 取代 2026-11-11 的「空白处长按跳过」。
     *
     * 语义照原版右键/`Esc` 的 `MesSkip`（`MainWindow.cs:814-816` → `EmueraConsole.cs:1371-1373`）：
     * 开着的会话里，每个「按任意键继续」等待点都会自动补一条 skip，引擎一口气跑过连续
     * `NeedValue=false` 的等待，撞到取值等待（指令菜单）自停；`FORCEWAIT` 的刹车页不跳
     * （[MainActivity.refreshShell] 读 `GameHost.awaitingAnyKeyStopsSkip` 守那一闸）。
     * 与方向锁/键盘同一套线（24dp、2.2px 描边、圆角端点）与同一条点击抖动动效；
     * 激活只变线条色、无底色。
     */
    @Composable
    private fun SkipToggle(active: Boolean, onClick: () -> Unit) {
        val shake = rememberClickShake()
        val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
        ShellIconButton(
            label = if (active) copy.skipToggleOn else copy.skipToggleOff,
            onClick = { shake.click(onClick) },
        ) {
            Canvas(modifier = Modifier.size(24.dp).rotate(shake.degrees)) {
                val tone = if (active) ShellIconTone.active else ShellIconTone.idle
                val stroke = 2.2f * density
                // 双箭头「⏩」：两个右向尖角，一眼是快进而不是播放/暂停。
                val top = size.height * SKIP_CHEVRON_TOP
                val mid = size.height * SKIP_CHEVRON_MID
                val bottom = size.height * SKIP_CHEVRON_BOTTOM
                val w = size.width
                fun chevron(from: Float) {
                    val tip = from + w * SKIP_CHEVRON_SPAN
                    drawPath(
                        Path().apply {
                            moveTo(from, top)
                            lineTo(tip, mid)
                            lineTo(from, bottom)
                        },
                        color = tone,
                        style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
                chevron(w * SKIP_CHEVRON_FIRST)
                chevron(w * SKIP_CHEVRON_SECOND)
            }
        }
    }

/**
     * 底边的小抓手（取代原来的「上滑输入」大黑条）。
     *
     * 形态：52×14dp 的圆角小突起 + 中间一枚 `︿`，半透明深底 —— 不再遮画面。
     * 交互：默认贴右侧（`fraction` 缺省 0.97，位置记在 [UiPrefs.inputKnobFraction]）；
     * **可左右拖动**；点它、或手指在它上面**向上滑**都会把输入栏弹出来。
     * 输入栏展开后它自己隐藏（收起靠：上拖输入条 / 点屏幕其他地方 / 失焦 15 秒静置）。
     */
    @Composable
    private fun InputKnob(
        fraction: Float,
        areaWidth: Dp,
        onFractionChange: (Float) -> Unit,
        onFractionCommit: () -> Unit,
        onOpen: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
        val knobDensity = LocalDensity.current
        val areaPx = with(knobDensity) { areaWidth.toPx() }.coerceAtLeast(1f)
        var dragUp by remember { mutableFloatStateOf(0f) }
        Box(
            modifier = modifier
                .semantics { contentDescription = copy.inputKnobA11y }
                .offset(x = areaWidth * (fraction - 1f))
                .size(width = 52.dp, height = 14.dp)
                .background(
                    EratwInk.panelOverlay(),
                    RoundedCornerShape(topStart = ShellShape.ChipRadius, topEnd = ShellShape.ChipRadius),
                )
                // 单入口手势（2026-10-24 鹰眼实测修）：原来同时挂 clickable + draggable +
                // detectVerticalDragGestures，三者抢同一个 down —— 垂直拖的 pointerInput 先
                // 消费事件，`clickable` 永远收不到 tap、上滑也被横拖判据抢走，结果是
                // 「点抓手没反应、上滑也没反应」（画面变化 0.00%）。
                // 现在一个 awaitEachGesture 里分流：移动不足 touchSlop = 点击（开输入栏）；
                // 横向为主 = 左右挪位置；纵向为主且上滑 = 开输入栏。
                .pointerInput(areaPx, fraction) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var dx = 0f
                        var dy = 0f
                        var dragged = false
                        val slop = viewConfiguration.touchSlop
                        while (true) {
                            val ev = awaitPointerEvent()
                            val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            dx += change.positionChange().x
                            dy += change.positionChange().y
                            if (!dragged && (abs(dx) > slop || abs(dy) > slop)) dragged = true
                            if (dragged) {
                                change.consume()
                                if (abs(dx) >= abs(dy)) {
                                    onFractionChange((fraction + dx / areaPx).coerceIn(0.03f, 0.97f))
                                }
                            }
                        }
                        when {
                            !dragged -> onOpen()
                            abs(dy) > abs(dx) && dy < -slop -> onOpen()
                            abs(dx) >= abs(dy) -> onFractionCommit()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(width = 18.dp, height = 6.dp)) {
                val p = Path().apply {
                    moveTo(0f, size.height)
                    lineTo(size.width / 2f, 0f)
                    lineTo(size.width, size.height)
                }
                drawPath(p, color = EratwInk.textDim(), style = Stroke(width = 1.4f * this.density))
            }
        }
    }

    /** 输入条上方的抓握条：向下拖（>18px）收起输入条。 */
    @Composable
    private fun InputGrabBar(onDragDown: () -> Unit) {
    var dragAccum = 0f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp)
            .background(EratwInk.panel())
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragAccum > 18f) onDragDown()
                        dragAccum = 0f
                    },
                    onDragCancel = { dragAccum = 0f },
                ) { _, dragAmount -> dragAccum += dragAmount }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(4.dp)
                .background(EratwInk.overlayRule(), ShellShape.Bar),
        )
    }
}

/**
 * 展开态输入条：文本域 + 提交。
 *
 * 提交有三条入口，全部走同一个 [doSubmit]：
 * 1. 输入法「完成」/「前往」/「发送」（[KeyboardActions]）；
 * 2. 硬件/外接键盘 Enter、小键盘 Enter（[onPreviewKeyEvent]，部分输入法把「完成」
 *    当普通回车键发，单靠 `onDone` 会漏）；
 * 3. 右侧「提交」按钮。
 *
 * 250ms 冷却防同一次按下被 IME 同时报成 action + key event（原版一次回车只交一条）。
 * **只有宿主接手（返回 true）才收起**；VM 已停/没有去处时保持输入条与文字，提示留在
 * [ShellState.hint] 上，不再“框没了、值也没交”。
 */
@Composable
private fun InputBar(
    state: ShellState,
    onSubmit: (String) -> Boolean,
    onInputChanged: (String) -> Unit = {},
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    // 展开即取焦（原版文本框常驻且就在键盘焦点上：`MainWindow.cs:112`、`:210`、
    // `:727-728`，全仓没有一处 `Visible`/焦点切换）。移植侧收起态只剩一枚底边抓手，
    // 「框浮出来了但焦点还在画布上」等于**框在、键不来**，玩家还得再点一下框 —— 那一步
    // 没有任何视觉暗示，正是「标题屏点不动」里最隐蔽的一环（eraKanColle 姓名输入那次
    // `INPUTS_SELECT` 等待：`InputAutoOpen` 只负责把条浮出来，软键盘要靠这里抬）。
    // 只在输入条进入组合时跑一次：收起 → 再展开是新的一次组合，会再取一次焦。
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // 先等这一帧的挂载落地：节点还没 attach 时 `requestFocus` 会抛
        // 「FocusRequester is not initialized」/ IllegalStateException。这一发只是
        // 「顺手把软键盘抬起来」，失败不该把整块壳层带走（下次展开会再来一次）。
        withFrameNanos { }
        runCatching { fieldFocus.requestFocus() }
    }
    // 初值取「已经过了冷却」：`0` 在刚开机的 250ms 窗口里会让第一次提交被吃掉。
    var lastSubmitAt by remember { mutableLongStateOf(-SUBMIT_DEBOUNCE_MS) }

    val doSubmit: () -> Unit = submit@{
        // 用 elapsedRealtime 而不是 currentTimeMillis：后者是墙上时钟，NTP 校时/时区跳变
        // 会让 `now - lastSubmitAt` 变成负数，负数同样 < 250 ⇒ 提交被冷却闸吃掉。
        val now = SystemClock.elapsedRealtime()
        if (now - lastSubmitAt < SUBMIT_DEBOUNCE_MS) return@submit
        lastSubmitAt = now
        if (onSubmit(state.input)) {
            state.inputFocused = false
            state.inputVisible = false
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(EratwInk.panel())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 负号开关（DEV-07）：Android 的数字键盘没有负号键，而原版整数取值走
        // `long.TryParse`、收负数（EmueraConsole.cs:1125）。这里补一枚「±」，只在整数等待
        // （`numberKeyboard`）时出现；文本变换是纯函数，见 InputBarState.toggleSign。
        if (state.numberKeyboard) {
            TextButton(
                onClick = {
                    state.input = InputBarState.toggleSign(state.input)
                    onInputChanged(state.input)
                },
                modifier = Modifier.size(ShellSpace.TouchMin),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                shape = ShellShape.Chip,
                colors = ShellButton.text(EratwInk.accent()),
            ) {
                Text("±", style = ShellType.Figure)
            }
            Spacer(Modifier.width(6.dp))
        }
        OutlinedTextField(
            value = state.input,
            onValueChange = {
                state.input = it
                onInputChanged(it)
            },
            modifier = Modifier
                .weight(1f)
                .focusRequester(fieldFocus)
                .onFocusChanged { state.inputFocused = it.isFocused }
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter)
                    ) {
                        doSubmit()
                        true
                    } else {
                        false
                    }
                },
            placeholder = { Text(state.hint, color = EratwInk.textMuted(), style = ShellType.Body) },
            singleLine = true,
            // 输入区的字样只取壳层字阶：系统主题的 typography 默认字阶与本壳层不是一族 ——
            // 壳层没有装配自己的 M3 主题，混用会让输入框文字与旁边按钮不成一族。
            textStyle = ShellType.Body.copy(color = EratwInk.text()),
            keyboardOptions = KeyboardOptions(
                keyboardType = if (state.numberKeyboard) KeyboardType.Number else KeyboardType.Text,
                imeAction = ImeAction.Done,
            ),
            // 有些输入法把「完成」报成 Go/Send；三条都接，配合 250ms 冷却不会重复提交。
            keyboardActions = KeyboardActions(
                onDone = { doSubmit() },
                onGo = { doSubmit() },
                onSend = { doSubmit() },
            ),
            shape = ShellShape.Chip,
            // 输入框配色只在 ShellField 里定义一份（四挡齐备），本处不再自写色值。
            colors = ShellField.outlined(),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = { doSubmit() },
            shape = ShellShape.Chip,
            colors = ButtonDefaults.buttonColors(
                containerColor = EratwInk.raised(),
                contentColor = EratwInk.text(),
            ),
        ) {
            Text(copy.submitButton, style = ShellType.Body)
        }
    }
}

/**
 * 螺旋图标（右侧选项栏开关）：点击后图标旋转 0↔180°，栏位随之滑出/收起。
 *
 * 用 Canvas 手画阿基米德螺线（Material 图标集里没有螺线；emoji 会带彩色，不适合深色壳层）。
 * 容器（40dp 命中区/激活底/读屏标签）走 [ShellIconButton]：与键盘、方向锁同一套外壳，
 * 激活底色是收口统一时新增的观感（此前只有描边变色）。
 */
@Composable
private fun SpiralToggle(expanded: Boolean, onClick: () -> Unit) {
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = ShellMotion.Turn,
    )
    ShellIconButton(
        label = if (expanded) copy.railToggleExpanded else copy.railToggleCollapsed,

        onClick = onClick,
    ) {
        Canvas(modifier = Modifier.size(24.dp).rotate(rotation)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = size.minDimension / 2f - 1f
            val turns = 2.2f
            val steps = 96
            val path = Path()
            for (i in 0..steps) {
                val t = i / steps.toFloat()
                val angle = t * turns * 2f * Math.PI.toFloat()
                val radius = maxRadius * t
                val x = center.x + radius * cos(angle)
                val y = center.y + radius * sin(angle)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = if (expanded) ShellIconTone.active else ShellIconTone.idle,
                style = Stroke(width = 2.2f * density),
            )
        }
    }
}

/**
 * 齿轮图标（设置入口）：与 [SpiralToggle] 同一套线（24dp 画布、2.2px 描边、灰
 * `0xFF8A8A8A`、40dp 命中区），点击后**逆时针**转半圈再进设置页。
 *
 * 画法改成「八齿闭合轮廓 + 中心轴孔」：旧版是圆环外插八根断开的短径向线，缩到
 * 24dp 后齿与轮体分离、远看像一朵菊花，认不出是设置。现在把齿根与齿顶连成一条
 * 闭合轮廓，齿冠有宽度、轮体连成整环，中心再留轴孔，一眼就是齿轮。
 *
 * 方向刻意与螺旋相反：螺旋展开是 +180°（顺时针），这里每次点击 -180°——两枚图标
 * 都是「转半圈」，转向相反，玩家不会把设置误认成选项栏开关。`turns` 只减不加，
 * 连点就是连续逆时针转；设置页返回后停在 -180° 的整数倍，图形对称，看不出残留。
 */
@Composable
private fun SettingsGearButton(onClick: () -> Unit) {
    var turns by remember { mutableIntStateOf(0) }
    val rotation by animateFloatAsState(
        targetValue = turns * -180f,
        animationSpec = ShellMotion.Turn,
    )
    ShellIconButton(
        label = "设置",
        onClick = {
            turns -= 1
            onClick()
        },
    ) {
        Canvas(modifier = Modifier.size(24.dp).rotate(rotation)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val stroke = 2.2f * density
            val unit = size.minDimension
            val root = unit * 0.30f
            val tip = unit * 0.45f
            val teeth = 8
            val step = (2f * Math.PI.toFloat() / teeth) / 4f
            val gear = Path()
            for (i in 0 until teeth) {
                val base = i * (2f * Math.PI.toFloat() / teeth)
                // 每个齿四个顶点：齿根起、齿顶起、齿顶终、齿根终；逐点连成带齿冠的整环。
                val radii = floatArrayOf(root, tip, tip, root)
                for (j in radii.indices) {
                    val angle = base + j * step
                    val radius = radii[j]
                    val x = center.x + radius * cos(angle)
                    val y = center.y + radius * sin(angle)
                    if (i == 0 && j == 0) gear.moveTo(x, y) else gear.lineTo(x, y)
                }
            }
            gear.close()
            drawPath(
                path = gear,
                color = ShellIconTone.idle,
                // 齿根是锐角，默认 miter 会在 24dp 下顶出毛刺；圆角连接与壳层其余线性图标同一笔触。
                style = Stroke(width = stroke, join = StrokeJoin.Round),
            )
            drawCircle(
                color = ShellIconTone.idle,
                radius = unit * 0.115f,
                center = center,
                style = Stroke(width = stroke),
            )
        }
    }
}

/**
 * 方向锁（键盘左侧）：锁住当前屏幕方向，不随传感器翻转、也不转竖屏。
 *
 * 语义：锁定 = `ActivityInfo.SCREEN_ORIENTATION_LOCKED`，冻在点击那一刻的方向；
 * 解锁 = `SCREEN_ORIENTATION_SENSOR_LANDSCAPE`，显式写回 manifest 的 `sensorLandscape`
 * （AndroidManifest.xml:101，`configChanges` 已含 orientation，切换不重建 Activity）。
 * 解锁**不能**用 `SCREEN_ORIENTATION_UNSPECIFIED`：那会把方向决定权交给系统自动旋转
 * 偏好，手机开着系统旋转锁（竖屏）时游戏会被钉死在竖屏（2026-11-04 玩家反馈）。
 * 会话级开关、不持久化：跨进程恢复「锁定」会把方向冻在冷启动那一刻（竖持解锁屏幕
 * 就困在竖屏），困惑大于收益 —— 想锁每次启动点一下。
 *
 * 图标：Canvas 手画挂锁，视觉重量对齐键盘（锁体占画布约 80% 宽，键盘外框 88%），
 * 与键盘/螺旋同一套线（24dp、2.2px 描边、圆角端点）；开锁时梁身左移、右腿抬离锁体
 * （终角 35 度），闭锁时对称扣合，一眼分得出锁没锁。点击反馈走 [ClickShakeState]
 * （与键盘同一份动效），激活只变线条色、无底色。
 */
@Composable
private fun OrientationLockToggle(locked: Boolean, onClick: () -> Unit) {
    val shake = rememberClickShake()
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    ShellIconButton(
        label = if (locked) copy.orientationLocked else copy.orientationUnlocked,
        onClick = { shake.click(onClick) },
    ) {
        Canvas(modifier = Modifier.size(24.dp).rotate(shake.degrees)) {
            val tone = if (locked) ShellIconTone.active else ShellIconTone.idle
            val stroke = 2.2f * density
            // 锁体：宽体圆角矩形（画布 80% 宽），视觉重量对齐键盘外框。
            val bodyLeft = size.width * 0.10f
            val bodyRight = size.width * 0.90f
            val bodyTop = size.height * 0.44f
            val bodyBottom = size.height * 0.86f
            drawRoundRect(
                color = tone,
                topLeft = Offset(bodyLeft, bodyTop),
                size = Size(bodyRight - bodyLeft, bodyBottom - bodyTop),
                cornerRadius = CornerRadius(3f * density, 3f * density),
                style = Stroke(width = stroke),
            )
            // 锁梁：大半圆弧，两腿落在锁体上沿。闭锁对称扣合；开锁梁身左移、
            // 扫过 215 度让右腿抬离锁体（终角 35 度），一眼分得出锁没锁。
            val shackleR = size.width * 0.24f
            val arcCx = if (locked) size.width / 2f else bodyLeft + shackleR * 0.9f
            drawArc(
                color = tone,
                startAngle = 180f,
                sweepAngle = if (locked) 180f else 215f,
                useCenter = false,
                topLeft = Offset(arcCx - shackleR, bodyTop - shackleR),
                size = Size(shackleR * 2f, shackleR * 2f),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            // 锁孔：锁体中心一枚小圆点（比键盘点阵略大，是这一枚唯一的细节点）。
            drawCircle(
                color = tone,
                radius = 1.8f * density,
                center = Offset((bodyLeft + bodyRight) / 2f, (bodyTop + bodyBottom) / 2f),
            )
        }
    }
}

/** 普通右栏按钮的不可变显示参数。 */
private data class OptionChipSpec(
    val label: String,
    val ordinal: Int?,
    /** 普通文字按钮的显式前景色；色块按钮走 PaletteChipRow，不走这里。 */
    val textColorRgb: Int? = null,
)

/**
 * 右侧选项栏的一枚**紧凑**按钮（2026-10-24 重做，适配一屏 20+ 选项）。
 *
 * 普通按钮只会用这一条通路：单行标题（超出省略号）占满按钮，序号退到右上角作浅绿小角标。
 * 原按钮有显式颜色时只染底色/自适应字色，不加左侧色块，也不进入调色板识别。
 *
 * 手势走**单条路**（2026-11-11）：`combinedClickable` 同时接短按与长按 —— 不能外面再套
 * 一层 `pointerInput` 长按、里面留 Button 的短按，那会「长按松手又补一发短按」（两层
 * 手势探测器互不知道对方消费了事件）。禁用态照 Button 的配色口径压暗，读屏仍是按钮。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OptionChipButton(
    spec: OptionChipSpec,
    metrics: RailMetrics,
    enabled: Boolean = true,
    /** 这一行实际摆几枚：只用于角标让位宽度的上限（见 [railBadgeReserve]）。 */
    perRow: Int = RAIL_MAX_CHIPS_PER_ROW,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val containerColor = Color(railContainerArgb(spec.textColorRgb))
    val contentColor = Color(railContentArgb(spec.textColorRgb))
    Box(
        modifier = modifier
            .height(metrics.buttonHeight)
            .clip(RAIL_BUTTON_SHAPE)
            .background(if (enabled) containerColor else containerColor.copy(alpha = DISABLED_ALPHA))
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        OptionChipLabel(
            spec = spec,
            metrics = metrics,
            perRow = perRow,
            contentColor = if (enabled) contentColor else COLOR_DISABLED_CONTENT,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        )
    }
}

/** 按钮正文：可选的右上角序号 + 单行标题。 */
@Composable
private fun OptionChipLabel(
    spec: OptionChipSpec,
    metrics: RailMetrics,
    /** 这一行实际摆几枚：角标让位上限按它算（见 [railBadgeReserve]）。 */
    perRow: Int = RAIL_MAX_CHIPS_PER_ROW,
    contentColor: Color,
    modifier: Modifier,
) {
    val cornerBadge = spec.ordinal?.takeIf {
        spec.label.isNotEmpty() && spec.label != it.toString()
    }
    Box(modifier = modifier) {
        if (cornerBadge != null) {
            Text(
                text = "$cornerBadge",
                color = if (spec.textColorRgb != null) {
                    contentColor.copy(alpha = BADGE_ALPHA)
                } else {
                    COLOR_BADGE
                },
                fontSize = metrics.badgeTextSize,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 1.dp, end = 1.dp),
            )
        }
        val visibleLabel = spec.label.ifEmpty { spec.ordinal?.toString().orEmpty() }
        if (visibleLabel.isNotEmpty()) {
            val badgeReserve = cornerBadge?.let {
                railBadgeReserve(it.toString().length, metrics, perRow)
            } ?: 0.dp
            Text(
                text = visibleLabel,
                // 按钮体是 Box（非 Button/Surface），没有 LocalContentColor 可继承：
                // 不点色就落回 Material3 默认的黑色字，压在深绿底+黑屏上等于看不见。
                color = contentColor,
                fontSize = metrics.labelTextSize,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth()
                    .padding(end = badgeReserve),
            )
        }
    }
}

/**
 * 密集调色板的一整行：**一个 Canvas 画 8 个色块**，而不是 8 个 Compose 可点击组件。
 *
 * 这是布娃娃系统 128 色调色板的内存/重组收口点：
 * - 16 行 × 8 格若每格一个组件，会长期挂着 128 个 clickable 节点与 ripple 状态；
 * - 现在每行只有一个 Canvas + 一个 pointerInput，整屏调色板从 128 个交互节点降到 16 个；
 * - 色块填充、描边与点击命中都在同一套行内几何上算，点击仍提交原 [ConsoleOption.value]。
 *
 * 无障碍用行级描述 + 每色一条 custom action，仍能逐色选择。
 */
@Composable
private fun PaletteChipRow(
    row: RailLayoutRow,
    metrics: RailMetrics,
    enabled: Boolean,
    onOption: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = row.chips
    val columns = row.paletteColumns ?: return
    val density = LocalDensity.current
    val gapPx = with(density) { RAIL_ROW_SPACING.toPx() }
    val cornerPx = with(density) { PALETTE_CORNER_DP.dp.toPx() }
    val strokePx = with(density) { 1.dp.toPx() }
    val description = "调色板 ${options.size} 色"
    Canvas(
        modifier = modifier
            .height(metrics.buttonHeight)
            .pointerInput(options, columns, enabled, gapPx) {
                if (enabled) {
                    detectTapGestures { at ->
                        paletteIndexAt(at.x, size.width.toFloat(), columns, options.size, gapPx)
                            ?.let { onOption(options[it].submitValue) }
                    }
                }
            }
            .semantics {
                contentDescription = description
                customActions = if (enabled) {
                    options.map { option ->
                        CustomAccessibilityAction(label = railColorLabel(option.colorRgb ?: 0)) {
                            onOption(option.submitValue)
                            true
                        }
                    }
                } else {
                    emptyList()
                }
            },
    ) {
        val cellWidth = paletteCellWidth(size.width, columns, gapPx)
        options.forEachIndexed { index, option ->
            val rgb = option.colorRgb ?: return@forEachIndexed
            val left = index * (cellWidth + gapPx)
            val topLeft = Offset(left, 0f)
            val cellSize = Size(cellWidth, size.height)
            val radius = CornerRadius(cornerPx, cornerPx)
            drawRoundRect(
                color = Color(railSwatchArgb(rgb)),
                topLeft = topLeft,
                size = cellSize,
                cornerRadius = radius,
            )
            drawRoundRect(
                color = Color(railSwatchBorderArgb(rgb)),
                topLeft = topLeft,
                size = cellSize,
                cornerRadius = radius,
                style = Stroke(width = strokePx),
            )
        }
    }
}

/** 一格的绘制宽：总宽扣掉列间空隙后按列数均分，极小屏也不允许 ≤0。 */
internal fun paletteCellWidth(width: Float, columns: Int, gapPx: Float): Float {
    val gaps = gapPx.coerceAtLeast(0f) * (columns.coerceAtLeast(1) - 1)
    return ((width - gaps) / columns.coerceAtLeast(1)).coerceAtLeast(1f)
}

/**
 * 调色板行内的点击命中：返回 [0, optionCount) 的格序号，点在列间空隙或行外返回 null。
 *
 * 纯函数，供 Canvas 手势与 JVM 单测共用；列宽算法必须与 [PaletteChipRow] 的绘制同源。
 */
internal fun paletteIndexAt(
    x: Float,
    width: Float,
    columns: Int,
    optionCount: Int,
    gapPx: Float,
): Int? {
    val valid = x >= 0f && width > 0f && columns > 0 && optionCount > 0
    val cellWidth = paletteCellWidth(width, columns, gapPx)
    val slot = cellWidth + gapPx.coerceAtLeast(0f)
    val index = if (valid) (x / slot).toInt() else -1
    return index.takeIf {
        valid && it in 0 until optionCount && x <= it * slot + cellWidth
    }
}

/**
 * 普通文字按钮的底色：深绿底只混入 32% 目标色，既让玩家看出原按钮颜色，
 * 又不把文字对比度打穿；null 返回改动前的原底色。
 */
internal fun railContainerArgb(colorRgb: Int?): Int {
    if (colorRgb == null) return ARGB_RAIL_BASE
    val tint = mixRgb(RAIL_BASE_RGB, colorRgb, RAIL_COLOR_TINT)
    return (RAIL_BASE_ALPHA shl SHIFT_ALPHA) or tint
}

/** 按混色后的亮度自动选深/浅字，亮黄、白、浅青等极端色也可读。 */
internal fun railContentArgb(colorRgb: Int?): Int {
    if (colorRgb == null) return ARGB_TEXT_LIGHT
    val bg = railContainerArgb(colorRgb) and RGB_MASK
    return if (rgbLuminance(bg) > LUMINANCE_TEXT_DARK) ARGB_TEXT_DARK else ARGB_TEXT_LIGHT
}

/** 调色板色格的精确填充、描边与读屏文本；黑/白两端靠对比描边保留边界。 */
internal fun railSwatchArgb(colorRgb: Int): Int =
    ARGB_OPAQUE_BLACK or (colorRgb and RGB_MASK)

internal fun railSwatchBorderArgb(colorRgb: Int): Int =
    if (rgbLuminance(colorRgb and RGB_MASK) > LUMINANCE_SWATCH_BORDER) {
        ARGB_BORDER_ON_LIGHT
    } else {
        ARGB_BORDER_ON_DARK
    }

internal fun railColorLabel(colorRgb: Int): String =
    java.lang.String.format(java.util.Locale.ROOT, COLOR_HEX_FORMAT, colorRgb and RGB_MASK)

private const val RAIL_BASE_RGB = 0x2A3A2A
private const val RAIL_BASE_ALPHA = 0xE6
private const val RAIL_COLOR_TINT = 0.32f

/** 普通（无色块）右栏按钮底：由 [EratwInk] 的基准色 + 本文件的不透明度合成，不再手抄一份 ARGB。 */
private val ARGB_RAIL_BASE = (RAIL_BASE_ALPHA shl SHIFT_ALPHA) or (EratwInk.railButtonArgb() and RGB_MASK)
/**
 * 游戏自绘按钮（HTML `color` 属性）的对比度常量。
 *
 * 这一组**不是**壳层墨色：它们要跟语料任意给的颜色算对比度（见 [readableTextOn]），深字 / 浅字
 * 两端与描边都按「压在玩家自定义色块上」标定。壳层自己的面板与字色仍在 [EratwInk]，
 * 这里只取它的两端值，不另立一套。
 */
private val ARGB_TEXT_LIGHT = EratwInk.textArgb()
private val ARGB_TEXT_DARK = 0xFF101010.toInt()
private val COLOR_DISABLED_CONTENT = EratwInk.textMuted()
private val ARGB_OPAQUE_BLACK = EratwInk.backgroundArgb()
private val ARGB_BORDER_ON_LIGHT = 0x66000000.toInt()
private val ARGB_BORDER_ON_DARK = 0x99FFFFFF.toInt()
private val COLOR_BADGE = EratwInk.badgeFill()
private const val BADGE_ALPHA = 0.75f

private const val RGB_MASK = 0xFFFFFF
private const val BYTE_MASK = 0xFF
private const val SHIFT_RED = 16
private const val SHIFT_GREEN = 8
private const val SHIFT_BLUE = 0
private const val LUMINANCE_RED = 0.2126f
private const val LUMINANCE_GREEN = 0.7152f
private const val LUMINANCE_BLUE = 0.0722f
private const val LUMINANCE_MAX = 255f
private const val LUMINANCE_TEXT_DARK = 0.45f
private const val LUMINANCE_SWATCH_BORDER = 0.62f
private const val BYTE_MAX = 255
private const val SHIFT_ALPHA = 24
private const val WEIGHT_MIN = 0f
private const val WEIGHT_MAX = 1f
private const val DISABLED_ALPHA = 0.4f
private const val PALETTE_CORNER_DP = 5f
private const val COLOR_HEX_FORMAT = "#%06X"

private fun mixRgb(base: Int, overlay: Int, weight: Float): Int {
    val w = weight.coerceIn(WEIGHT_MIN, WEIGHT_MAX)
    fun channel(shift: Int): Int {
        val a = (base shr shift) and BYTE_MASK
        val b = (overlay shr shift) and BYTE_MASK
        return (a + (b - a) * w).toInt().coerceIn(0, BYTE_MAX)
    }
    return (channel(SHIFT_RED) shl SHIFT_RED) or
        (channel(SHIFT_GREEN) shl SHIFT_GREEN) or channel(SHIFT_BLUE)
}

private fun rgbLuminance(rgb: Int): Float {
    val r = (rgb shr SHIFT_RED) and BYTE_MASK
    val g = (rgb shr SHIFT_GREEN) and BYTE_MASK
    val b = (rgb shr SHIFT_BLUE) and BYTE_MASK
    return (LUMINANCE_RED * r + LUMINANCE_GREEN * g + LUMINANCE_BLUE * b) / LUMINANCE_MAX
}

/**
 * 覆盖层专用：把落在这一层上的指针事件全部标为已消费（DEV-03）。
 *
 * 为什么必须显式消费：覆盖层根原来只有 `Box + background`，而 Compose 的命中路径只收带指针
 * 修饰符的节点 —— 没有这一层修饰符时，触摸直接落下层去：控制台视图（`AndroidView`）收到点击，
 * 右上角「设置」这类 Compose 按钮也照常响应；解包中点进设置再重启，等于把首启解包搅成两份
 * （放大 DEV-02）。
 *
 * 用法：盖在覆盖层根里、**排在内容之前**（内容在上、消费层在下），所以失败屏的「回到标题」
 * 「重试」这类内部按钮仍是最上层的命中节点、照常可点；点空白处只有这一层命中，整条指针流被
 * 吃掉。消费的是**整条**指针流（按下/移动/抬起全标记已消费），不是只识别单击 —— 下层既收不到
 * 点，也收不到滑。
 */
private fun Modifier.consumeAllPointerEvents(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            event.changes.forEach { change -> change.consume() }
        }
    }
}

/**
 * 装载覆盖层：按 [UiPrefs.loadingStyle] 分「像素风（缺省）」/「现代风」两版。
 *
 * 玩家面上只留「正在进入这个世界」这一件事：条目数、游戏根、产物目录、adb 提示这些排障
 * 读数一律不进这里（2026-10-23 负责人反馈：首启屏整屏都是 `随包数据已就位（10256 个条目 /
 * 734 MiB）` —— 技术字直面玩家）。排障读数仍在控制台与失败屏上。
 *
 * 覆盖时机：从启动一直盖到画面**第一帧非空内容落笔之后**
 * （`CanvasConsoleView.onFirstContentFrame`）。4.980 那一刻是脚本自己画的
 * 「少女祈祷中」进度条首帧；4.981 已删掉那段脚本进度条，那一刻是标题页首帧 ——
 * 两个版本都不再在「加载页」与「可见画面」之间露空屏。
 */
@Composable
private fun LoadingOverlay(state: ShellState) {
    when (UiPrefs.loadingStyle(LocalContext.current)) {
        UiPrefs.LoadingStyle.PIXEL -> PixelLoadingOverlay(state)
        UiPrefs.LoadingStyle.MODERN -> ModernLoadingOverlay(state)
    }
}

/**
 * 像素风：方块进度条 + 硬边框 + 粗等宽字 —— 对着游戏本身的 2000 年代文字游戏画风。
 *
 * 为什么不用「真的点阵字体文件」：本机没有可合法随包的中文点阵字体（语料里的 Saitamaar 是
 * 字符画字体、只覆盖日文；OFL 的中文点阵字体今天下载源被限流）。这里用等宽字体 + 大字号
 * 间距 + 方块条 + 扫描线做出同一种观感，等哪天字体到位只换 `fontFamily` 一处。
 */
@Composable
private fun PixelLoadingOverlay(state: ShellState) {
    val progress = state.progress
    val context = LocalContext.current
    val copy = PortraitShellCopy.ofLoading(context, UiPrefs.settingsLanguage(context))
    val gameName = ShellBrand.gameName(context)
    val headline = loadingHeadlineForDisplay(gameName, copy.loadingPixelHeadline)
    // 真点阵字体（Ark Pixel 12px 等宽 zh_hans，OFL-1.1，见 assets/licenses/）
    val pixelFont = EratwPixelFont.family
    val blink = rememberInfiniteTransition(label = "pixel-blink")
    val pulse by blink.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(ShellMotion.Pulse),
        label = "pulse",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(EratwInk.bootBg()),
        contentAlignment = Alignment.Center,
    ) {
        // 指针消费层（DEV-03）：整屏、排在内容之前 ⇒ 内部可点项在它上面，其余点击被吃掉。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .consumeAllPointerEvents(),
        )
        // 扫描线（廉价：整屏每 3dp 一条 1px 半透明黑线）
        Canvas(modifier = Modifier.fillMaxSize()) {
            var y = 0f
            while (y < size.height) {
                drawLine(
                    color = EratwInk.consoleScanline(),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                )
                y += 9f
            }
        }
        Column(
            modifier = Modifier.width(320.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = gameName,
                color = EratwInk.bootTitle(),
                style = bootTitleStyle(gameName),
                letterSpacing = BOOT_TITLE_LETTER_SPACING,
                fontFamily = pixelFont,
                textAlign = TextAlign.Center,
                maxLines = 2,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = copy.porterTagline,
                color = EratwInk.bootSubtitle(),
                style = ShellType.Caption,
                fontFamily = pixelFont,
                textAlign = TextAlign.Center,
            )
            if (headline.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = headline,
                    color = EratwInk.bootSubtitle(),
                    style = ShellType.Caption,
                    fontFamily = pixelFont,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(26.dp))
            // 方块进度条：24 格，点亮的格数 = 进度；未知总量时留一格闪烁
            val cells = 24
            val lit = when {
                progress != null -> (progress * cells).toInt().coerceIn(0, cells)
                else -> 0
            }
            Row(
                modifier = Modifier
                    .border(1.dp, EratwInk.bootFrame())
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                repeat(cells) { i ->
                    val on = i < lit || (progress == null && i == (pulse * cells).toInt().coerceIn(0, cells - 1))
                    Box(
                        modifier = Modifier
                            .width(10.dp)
                            .height(12.dp)
                            .background(if (on) EratwInk.bootCellOn() else EratwInk.bootCellOff()),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = if (progress != null) "[ ${(progress * 100).toInt()}% ]" else "[ ... ]",
                color = EratwInk.bootPercent(),
                style = ShellType.Caption,
                fontFamily = pixelFont,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "▶ " + state.loadingTitle.ifEmpty { copy.loadingPreparingData },
                color = EratwInk.bootStage(),
                style = ShellType.Caption,
                fontFamily = pixelFont,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = copy.freeNotice,
                color = EratwInk.bootNotice(),
                style = ShellType.Overline,
                fontFamily = pixelFont,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 现代风：深色渐变底 + 细渐变进度条 + 轻字重（2026-10-23 首版）。 */
@Composable
private fun ModernLoadingOverlay(state: ShellState) {
    val progress = state.progress
    val context = LocalContext.current
    val copy = PortraitShellCopy.ofLoading(context, UiPrefs.settingsLanguage(context))
    val gameName = ShellBrand.gameName(context)
    val headline = loadingHeadlineForDisplay(gameName, copy.loadingModernHeadline)
    val transition = rememberInfiniteTransition(label = "loading")
    // 总量未知时来回扫的窄光带（已知总量时走填充，不画它）
    val sweep by transition.animateFloat(
        initialValue = -0.30f,
        targetValue = 1.30f,
        animationSpec = infiniteRepeatable(ShellMotion.Sweep),
        label = "sweep",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(EratwInk.modernBootBg()),
        contentAlignment = Alignment.Center,
    ) {
        // 指针消费层（DEV-03）：同像素风，整屏压在下层之上、排在内容之前。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .consumeAllPointerEvents(),
        )
        Column(
            modifier = Modifier.width(300.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = gameName,
                color = EratwInk.modernBootTitle(),
                style = bootTitleStyle(gameName),
                letterSpacing = MODERN_BOOT_TITLE_LETTER_SPACING,
                textAlign = TextAlign.Center,
                maxLines = 2,
            )
            Spacer(Modifier.height(7.dp))
            Text(
                text = copy.porterTagline,
                color = EratwInk.modernBootSubtitle(),
                style = ShellType.Caption,
                letterSpacing = MODERN_BOOT_LETTER_SPACING,
                textAlign = TextAlign.Center,
            )
            if (headline.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = headline,
                    color = EratwInk.modernBootSubtitle(),
                    style = ShellType.Caption,
                    letterSpacing = MODERN_BOOT_LETTER_SPACING,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(36.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(percent = 50)),
            ) {
                val w = size.width
                val h = size.height
                drawRect(color = EratwInk.modernBootTrack(), size = Size(w, h))
                if (progress != null) {
                    val filled = (w * progress).coerceIn(0f, w)
                    if (filled > 0f) {
                        drawRect(
                            brush = Brush.horizontalGradient(
                                listOf(EratwInk.modernBootFillStart(), EratwInk.modernBootFillEnd()),
                            ),
                            size = Size(filled, h),
                        )
                    }
                } else {
                    val band = w * 0.22f
                    // 两端全透明 = 光带只在中间一段亮起，扫过时不留下硬边。
                    val fade = EratwInk.modernBootTrack().copy(alpha = 0f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            listOf(fade, EratwInk.modernBootSweep(), fade),
                        ),
                        topLeft = Offset((w + band) * sweep - band, 0f),
                        size = Size(band, h),
                    )
                }
            }
            Spacer(Modifier.height(13.dp))
            Text(
                text = if (progress != null) "${(progress * 100).toInt()}%" else "· · ·",
                color = EratwInk.modernBootPercent(),
                style = ShellType.Caption,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = state.loadingTitle.ifEmpty { copy.loadingPreparingData },
                color = EratwInk.modernBootNote(),
                style = ShellType.Label,
            )
            Spacer(Modifier.height(18.dp))
            Text(
                text = copy.freeNotice,
                color = EratwInk.modernBootNote(),
                style = ShellType.Overline,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * 失败覆盖层：红标题 + 原文 + 「回到标题」/「少占内存再试」/「重试」。
 *
 * 标题与那句说明按 [kind] 选（[failureScreenTitle] / [failureScreenNote]）：游戏已经跑起来
 * 之后的终局不该说「启动失败」，也不该让玩家去检查产物目录。
 *
 * 两条出口的分工照原版：「回到标题」= `GotoTitle`（`EmueraConsole.cs:2569-2581`，
 * 进程内复位后重进标题）；「重试」= 拆会话重新装载（移植侧没有原版的 `Reboot()`
 * 半程语义可用， closest 是重启一局，见 `MainActivity.retryLoad`）。
 *
 * 「少占内存再试」（2026-10-28 低端机 OOM，2026-11 改名）只在「内存不够」这一族点亮：
 * 串行装载 + 段间强制回收，装载更慢但峰值更低 —— 512 MiB 挡本来就贴边，这是玩家能自救的
 * 唯一路径（不用记什么 adb 开关，一次点击）。**屏上不再出现「兼容/档」这类术语**：
 * 那颗按钮是什么、代价是什么、可能失败，[FailureOverlay] 用一句玩家话说完（判据在
 * [failureActions]，两族都亮；自动降档只对乙族，见 [shouldAutoRetryCompat]）。
 *
 * 「结束应用」（2026-10-30 玩家反馈「点过重试，但是重复报错了」）的点亮判据在
 * [failureActions]：旧版这一屏只有「重试」，而重试走的正是刚刚失败的那同一条路，
 * 玩家被留在圈里。颜色与「重试」同深浅但偏暖，一眼分得开却不做成红色警示 ——
 * 它是**离开**，不是又一次尝试，存档已在盘上，这一步不毁任何东西。
 */
@Composable
private fun FailureOverlay(
    message: String,
    kind: FailureScreenKind,
    canBackToTitle: Boolean,
    canRetryCompat: Boolean,
    canExitApp: Boolean,
    exitIsRestart: Boolean,
    note: String?,
    reportReady: Boolean,
    onRetry: () -> Unit,
    onRetryCompat: () -> Unit,
    onBackToTitle: () -> Unit,
    onExitApp: () -> Unit,
    onCopyReport: () -> Unit,
    onShareReport: () -> Unit,
) {
    val copy = PortraitShellCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    val failureCopy = ShellFailureCopy.of(UiPrefs.settingsLanguage(LocalContext.current))
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(EratwInk.scrimOpaque()),
        contentAlignment = Alignment.Center,
    ) {
        // 指针消费层（DEV-03）：压在整屏、排在内容之前 ——「回到标题」「重试」在它上面，
        // 点按钮照旧生效；点其它地方全被吃掉，不会穿到下层控制台与右上角「设置」。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .consumeAllPointerEvents(),
        )
        Column(
            modifier = Modifier.width(520.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(failureScreenTitle(kind, failureCopy), color = EratwInk.danger(), style = FAILURE_TITLE_TYPE)
            Spacer(Modifier.height(12.dp))
            Text(message, color = EratwInk.text(), style = ShellType.Body)
            Spacer(Modifier.height(8.dp))
            Text(
                failureScreenNote(kind, canBackToTitle, failureCopy),
                color = EratwInk.textDim(),
                style = ShellType.Caption,
            )
            if (canRetryCompat) {
                // 玩家话，不带术语：这颗按钮慢在哪、省在哪、可能失败，一次说完。
                // 「也可能还是装不下」这一句是甲族（预检就判装不下）的必需交代 ——
                // 那一族的静态估算已经说上限不足，按下去仍有被系统杀进程的风险，
                // 所以这一次尝试必须是玩家的知情选择（判据见 shouldAutoRetryCompat）。
                Text(
                    copy.retryCompatNote,
                    color = EratwInk.textDim(),
                    style = ShellType.Caption,
                )
            }
            // 重试又失败的说明行：判据与「结束应用」同一处出（failureActions），
            // 只在一句话真的该说的时候占屏。
            if (exitIsRestart) {
                Text(
                    copy.exitIsRestartNote,
                    color = EratwInk.textDim(),
                    style = ShellType.Caption,
                )
            }
            note?.let {
                Text(it, color = EratwInk.danger().copy(alpha = 0.72f), style = ShellType.Caption)
            }
            Spacer(Modifier.height(20.dp))
            if (reportReady) {
                // 方案① 报错收集：玩家手动把报告发给开发者（剪贴板直贴群聊 / 系统分享面板）。
                // 次要按钮样式（小一号、暗底），不抢「重试 / 回到标题」的视觉主次。
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onCopyReport,
                        shape = ShellShape.Chip,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EratwInk.raised(),
                            contentColor = EratwInk.text(),
                        ),
                    ) {
                        Text(copy.copyReport, style = ShellType.Body)
                    }
                    Button(
                        onClick = onShareReport,
                        shape = ShellShape.Chip,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EratwInk.raised(),
                            contentColor = EratwInk.text(),
                        ),
                    ) {
                        Text(copy.shareReport, style = ShellType.Body)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            if (canBackToTitle) {
                Button(
                    onClick = onBackToTitle,
                    shape = ShellShape.Chip,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EratwInk.shareButton(),
                        contentColor = EratwInk.text(),
                    ),
                ) {
                    Text(copy.backToTitle, style = ShellType.Title)
                }
                Spacer(Modifier.height(10.dp))
            }
            if (canRetryCompat) {
                // 少占内存再试：与「回到标题」同款主按钮色 —— 它是内存不够时真正能救命的那颗，
                // 视觉上要压过普通「重试」（同一档反复重试还是同样的峰值，换档才是出路）。
                Button(
                    onClick = onRetryCompat,
                    shape = ShellShape.Chip,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EratwInk.shareButton(),
                        contentColor = EratwInk.text(),
                    ),
                ) {
                    Text(copy.retryCompatButton, style = ShellType.Title)
                }
                Spacer(Modifier.height(10.dp))
            }
            Button(
                onClick = onRetry,
                shape = ShellShape.Chip,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EratwInk.raised(),
                    contentColor = EratwInk.text(),
                ),
            ) {
                Text(copy.retryButton, style = ShellType.Title)
            }
            if (canExitApp) {
                // 「结束应用」排在最后：它是离开而不是又一次尝试。颜色与「重试」同深浅但偏暖，
                // 一眼分得开；不做成红色警示 —— 存档已在盘上，这一步不毁任何东西。
                //
                // 「重启应用」只出现在「上一局的内存还没释放」那一屏：那里的出路就是把进程
                // 换掉，按下去会杀掉本进程再由系统拉回来（见 MainActivity.exitApplication）。
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onExitApp,
                    shape = ShellShape.Chip,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EratwInk.exitButton(),
                        contentColor = EratwInk.text(),
                    ),
                ) {
                    Text(if (exitIsRestart) copy.exitAppRestart else copy.exitAppQuit, style = ShellType.Title)
                }
            }
            // 游戏名 + 版本号小字：玩家反馈往往只截这一屏，带上游戏名/版本/构建号就不用再来回问
            // 「你用的是哪一版、哪个游戏」。同一台机器上可能装了多款移植包（eratk / eraTW /
            // EAGLOV 的报错屏长得一模一样），只写版本号会让截图对不上款 —— 游戏名单独占一行、
            // 压在版本号**上面**（SHELL-PROFILE：值来自 `profile.json` 的 `gameName`）。
            // 排在最后、字号最小、色最淡，不抢上面任何一颗按钮的视觉主次。
            Spacer(Modifier.height(16.dp))
            Text(
                ShellBrand.gameName(LocalContext.current),
                color = EratwInk.textMuted(),
                style = ShellType.Overline,
            )
            Text(
                failureCopy.versionLine(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                color = EratwInk.textMuted(),
                style = ShellType.Overline,
            )
        }
    }
}






