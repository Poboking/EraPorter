package com.eratw.port.android

/**
 * Mod 管理卡（Wave 2F 自 SettingsActivity.kt 抽出）：清单主入口、搜索与来源筛选、行项、卸载 / 重编入口接线。
 *
 * 状态仍归 SettingsScreen 屏体（LazyColumn 回收不丢状态），本文件只做渲染与回调分发；卡内不写盘、不裁决启停，盘面语义在 ModEnablement / ModManageUninstall。
 */

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.eratw.port.android.ui.design.ShellButton
import com.eratw.port.android.ui.design.ShellField
import com.eratw.port.android.ui.design.ShellMotion
import com.eratw.port.android.ui.design.ShellPress
import com.eratw.port.android.ui.design.ShellProgress
import com.eratw.port.android.ui.design.ShellSkeletonRow
import com.eratw.port.android.ui.design.ShellSpace
import com.eratw.port.android.ui.design.ShellType
import com.eratw.port.android.ui.design.ShellVisibility

/**
 * Mod 管理卡的回调 + 语言口径合集（打包成一个形参，防 composable 形参表越过 detekt 阈值）。
 *
 * [onRetryInstall] 是回滚态重装的投递口（Lane DZ：只投数据队列，不碰会话引用）；
 * [recompileCopy] 是重编失败证据串的语言口径（与导入卡同一份；后台线程不碰语言源）；
 * [uninstallImpact] 是卸载确认前现取的只读影响预览（Lane uninstallpreview：读盘只读，
 * 删除语义仍在 [ModManageUninstall]，预览不写盘不删文件）。
 */
internal data class ModManageActions(
    val onToggle: (InstalledMod, Boolean) -> Unit,
    val onUninstall: (InstalledMod) -> Unit,
    val onRetryInstall: (InstalledMod) -> Unit,
    val recompileCopy: ModImportCopy,
    val uninstallImpact: (InstalledMod) -> List<String>,
    /**
     * task-179：该包盘面上的第三方代码态（null = 这个包没有代码产物，整行读数不出）。
     *
     * 与 [uninstallImpact] 同一注射口径：纯读 + 由屏体在闭包里捕 context / rt2 根，
     * 不新增 SettingsScreen 形参、不改 [ModManageCard] 的 5 参签名；本回调不写盘、不裁决装载。
     */
    val codeState: (InstalledMod) -> ModCodePackState?,
    /**
     * E1 批量启停的**一次成批**落盘口（null = 未接线，批量条不渲染）。
     *
     * 传进来的是已经算好的「真正要改的包 id + 目标态」，宿主必须**一次**调用里写完全部标记、
     * 只触发一次重扫 / 重开标记 / 提示——不许在这个回调里循环调 [onToggle]（那会 N 次重扫）。
     * 用可空默认而非必填：SettingsActivity 尚未接线时本卡保持原行为、编译不破。
     */
    val onBatchToggle: ((List<String>, Boolean) -> Unit)? = null,
)

/**
 * 「已安装的 Mod」管理卡（批2-3 列表 + task-2 管理面）：启停、详情展开、卸载、装载失败读数。
 *
 * 四类读数在界面上**分开报**（产品裁定，别混成一句）：
 * - 盘面扫描出的坏 manifest（[ModManageScan.skipped]，读不出来）；
 * - 本次运行装配链上报的装载失败（[ModManageReadouts.failures]，代码/声明问题）；
 * - 条目详情里的 `.erbm` 配对状态（数据包半成品问题）。
 * - 条目状态区的缺依赖行（ModDX2-C：`requires` 前置不在场，盘面静态事实、不随启停变）。
 *
 * 搜索 / 来源筛选（Lane modsearch）是**纯视图过滤**：值经 [ModManageFilterUi] 传入，真值在
 * `SettingsScreen` 体内（LazyColumn 回收卡时会丢卡内 `remember`）；过滤只决定画哪些行，装载
 * 失败读数仍按整张已装清单报。卸载走二次确认对话框（防玩家误删导入包）。卡里只用
 * `SettingsStrings` 三语文案，不内联玩家可见字面量。
 */
@Composable
internal fun ModManageCard(
    text: SettingsStrings,
    scan: ModManageScan,
    readouts: ModManageReadouts,
    filter: ModManageFilterUi,
    actions: ModManageActions,
) {
    // E1 排序 / 勾选随 [filter] 一起进来：原先是卡的第六个形参，折进视图状态束（见
    // [ModManageFilterUi] 的 KDoc）。卡签名保持 5 参是两条源码钉子的原话要求。
    val listUi = filter.list
    val versionsById = remember(readouts.versions) { readouts.versions.associateBy { it.packageId } }
    // E1：先按玩家选的键排序（纯函数），再套搜索 / 来源筛选；筛选只决定画哪些行。
    // 默认 KIND=ENABLED+desc 与旧「启用在前、按名不区分大小写」同序，接线前行为零变化。
    val sortedMods = remember(scan.mods, listUi.sortKey, listUi.descending) {
        ModListSorter.sort(scan.mods, listUi.sortKey, listUi.descending)
    }
    val visibleMods = filterInstalledMods(sortedMods, filter.query, filter.sourceFilter)
    // 折叠态默认展开（rememberSaveable 记住玩家选择）；收起后标题行仍带已装计数，随时能再打开。
    var expanded by rememberSaveable { mutableStateOf(true) }
    SettingsCard {
        CollapsibleHeading(
            title = text.modManageTitle,
            badge = scan.mods.size.takeIf { it > 0 }?.toString(),
            expanded = expanded,
            onToggle = { expanded = !expanded },
        )
        // 正文交 ShellVisibility：它内部固定套一列，不可能再出现「多个子项叠在同一行」。
        ShellVisibility(
            visible = expanded,
            enter = ShellMotion.disclosureEnter(),
            exit = ShellMotion.disclosureExit(),
        ) {
            ModManageIntro(
                text = text,
                scan = scan,
                filter = filter,
                visibleCount = visibleMods.size,
                scanning = readouts.scanning,
            )
            ModManageListBar(text = text, listUi = listUi, visibleMods = visibleMods, actions = actions)
            for (mod in visibleMods) {
                ModManageRow(
                    text = text,
                    mod = mod,
                    failure = readouts.failures[mod.packageId],
                    version = versionsById[mod.packageId],
                    actions = actions,
                    selected = listUi.selection.isSelected(mod.packageId).takeIf { listUi.batchLabels != null },
                    onSelectionToggle = { listUi.onSelectionChange(listUi.selection.toggle(mod.packageId)) },
                )
            }
            // 装载失败读数按**整张已装清单**渲染：它是本会话的诊断面，不该被搜索框藏起来。
            ModManageFailures(text, readouts.failures, scan.mods)
            ModManageBrokenLine(text, scan.skipped)
            ModHeirSection(text)
            Text(
                text = text.modManageHint,
                color = UiColors.TextMuted,
                style = ShellType.Label,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/**
 * 卡体上半段：引擎读数、生效时机、首扫进度、空态与筛选条（从 [ModManageCard] 拆出，压长函数）。
 *
 * [scanning] 只决定「首扫未完时别先说一个都没装」；重扫期间清单保留旧值，不出进度条。
 */
@Composable
internal fun ModManageIntro(
    text: SettingsStrings,
    scan: ModManageScan,
    filter: ModManageFilterUi,
    visibleCount: Int,
    scanning: Boolean,
) {
    // 引擎读数只在段首出现一次（不逐行重复）：玩家一眼看到本体内核支持到哪一版。
    Text(text.modVersionEngine(MOD_ENGINE_API_VERSION), color = UiColors.TextMuted, style = ShellType.Label)
    // 生效时机一次性说清（启停/卸载 = 下次进入游戏；重编 = 重开一局；per-mod 设置 = 本局
    // 下一拍）。说明行直接读 text 插在组合体里，不再给卡加形参。
    Text(
        text = text.modManageTakeEffectHint,
        color = UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 2.dp),
    )
    Text(text.modManageExpandHint, color = UiColors.TextMuted, style = ShellType.Label)
    // 首扫未完：只出细进度带 + 几行呼吸占位，不出「还没有安装任何 Mod」的空态（避免先空后满的闪烁）。
    if (scanning && scan.mods.isEmpty()) {
        ShellProgress(
            accent = LocalZoneAccent.current,
            modifier = Modifier.padding(top = 6.dp),
        )
        // 占位条给出「正在读出来」的体感：只转一条进度带时卡体上空着一大片，像卡住了。
        ShellSkeletonRow(lines = 2, modifier = Modifier.padding(top = 10.dp))
    }
    if (scan.mods.isEmpty()) {
        // 一个都没装：只报「还没装」，不出搜索/筛选控件（没东西可筛，控件只会误导）。
        if (!scanning) {
            Text(text.modManageEmpty, color = UiColors.TextMuted, style = ShellType.Caption)
        }
    } else {
        ModManageFilterBar(
            text = text,
            filter = filter,
            visibleCount = visibleCount,
            totalCount = scan.mods.size,
        )
        if (visibleCount == 0) {
            // 两态分开：这里是「筛选后没有匹配」，不是「一个都没装」。
            Text(text.modManageFilterEmpty, color = UiColors.TextMuted, style = ShellType.Caption)
        }
    }
}

/**
 * Mod 管理卡的逐包读数束（Lane modsearch）：装载失败 + 版本读数，都是本会话的只读快照。
 *
 * 与 [ModManageFilterUi] 分开成两个小束是为了让 [ModManageCard] 的形参留在 detekt
 * LongParameterList 默认阈值内，同时不把视图状态混进 [ModManageActions]。
 */
internal data class ModManageReadouts(
    val failures: Map<String, String>,
    val versions: List<ModVersionRow>,
    /** 首扫是否还在进行：卡体据此只出进度条、不先报「一个都没装」。 */
    val scanning: Boolean,
)

/**
 * Mod 列表的**视图状态束**：搜索 + 来源筛选（Lane modsearch），外加排序 / 批量勾选（E1，[list]）。
 *
 * 值 + 回写回调，真值在 [SettingsScreen] 体内（本屏是 LazyColumn，卡滚出视口会被回收，所以
 * 不落卡内 `remember`）。只影响「画哪些行」：不写盘、不改 marker、不参与装配裁决，也不影响
 * 启停 / 卸载 / 重试。
 *
 * 为什么 [list] 是**字段**而不是 `ModManageCard` 的第 6 个形参：卡签名被两条源码钉子钉在 5 参
 * （`ModTakeEffectTimingWiringTest:120-133` 数冒号、`ModReinstallRetryWireTest` 的
 * `assertSettingsScreenSignaturePinned` 逐字钉签名），原话是「视图状态收进 data class，
 * 不靠扁平形参堆」。E1 的排序 / 勾选本身就是视图状态，收进本束即可；再往卡上添形参，
 * 等于把那条纪律作废。
 */
internal data class ModManageFilterUi(
    val query: String,
    val sourceFilter: ModManageSourceFilter,
    val onQueryChange: (String) -> Unit,
    val onSourceFilterChange: (ModManageSourceFilter) -> Unit,
    /** E1 排序 + 批量勾选（[ModManageListUi]）。缺省 = 排序条 / 批量条都不渲染，卡保持原样。 */
    val list: ModManageListUi = ModManageListUi(),
)

/**
 * E1 排序 + 批量选择的视图状态束：真值在 `SettingsScreen` 体内（与 [ModManageFilterUi] 同因——
 * 卡是 LazyColumn 子项会被回收，选择态必须外提）。[selection] 与 [sortKey] 分列、切换排序
 * 只改 [sortKey] 不动 [selection]，满足「排序切换保持勾选不丢」。
 *
 * [labels] 为 null = 未接线（没有玩家可见文案），排序 / 批量条不渲染，卡保持原样。
 */
internal data class ModManageListUi(
    val sortKey: ModListSorter.SortKey = ModListSorter.SortKey.ENABLED,
    val descending: Boolean = true,
    val selection: ModBatchSelection = ModBatchSelection.Empty,
    val onSortChange: (ModListSorter.SortKey, Boolean) -> Unit = { _, _ -> },
    val onSelectionChange: (ModBatchSelection) -> Unit = {},
    /** 四个排序键的玩家可见标签（顺序 = NAME/SIZE/IMPORTED_AT/ENABLED）；null = 不出排序条。 */
    val sortLabels: List<String>? = null,
    /**
     * 升降序按钮的两个方向标签（**当前方向**，不是排序键名）；null = 不出方向按钮。
     *
     * 修的是接线中途发现的那个错：方向按钮不能借用某个排序键的标签（那样玩家看到的是
     * 「名称」而不是「降序」），必须由当前 [descending] 独立取值，判据见 [modSortDirectionLabel]。
     */
    val directionLabels: DirectionLabels? = null,
    /** 批量条上的「全选 / 全清 / 启用选中 / 停用选中」四个标签；null = 不出批量条。 */
    val batchLabels: BatchLabels? = null,
) {
    data class BatchLabels(
        val selectAll: String,
        val clear: String,
        val enable: String,
        val disable: String,
    )

    data class DirectionLabels(val ascending: String, val descending: String)
}

/**
 * 升降序按钮的**当前方向**标签（纯函数，单测直接点名）。
 *
 * 只按 [ModManageListUi.descending] 取标；与排序键标签完全解耦——这正是「方向按钮显示成
 * 第一个排序标签」那个 UI 错的判据。null 标签 = 不出按钮。
 */
internal fun modSortDirectionLabel(labels: ModManageListUi.DirectionLabels?, descending: Boolean): String? =
    when {
        labels == null -> null
        descending -> labels.descending
        else -> labels.ascending
    }

/**
 * 已装列表的搜索框 + 来源筛选条 + 计数行（Lane modsearch）。
 *
 * 控件状态由调用方（本屏局部 `remember`）持有，本函数只画控件、不持真值。筛选档文案复用
 * 来源标签（内置/数据包/导入），第一档「全部」用 [SettingsStrings.modManageFilterAll]。
 */
@Composable
internal fun ModManageFilterBar(
    text: SettingsStrings,
    filter: ModManageFilterUi,
    visibleCount: Int,
    totalCount: Int,
) {
    OutlinedTextField(
        value = filter.query,
        onValueChange = filter.onQueryChange,
        singleLine = true,
        label = { Text(text.modManageSearchLabel, style = ShellType.Caption) },
        textStyle = ShellType.Body,
        colors = ShellField.outlined(),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
    )
    SegmentedSwitcher(
        options = ModManageSourceFilter.entries,
        selected = filter.sourceFilter,
        labelOf = { source -> modSourceFilterLabel(text, source) },
        onSelected = filter.onSourceFilterChange,
        modifier = Modifier.padding(top = 6.dp),
    )
    Text(
        text = text.modManageFilterCount(visibleCount, totalCount),
        color = UiColors.TextMuted,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * E1 排序 + 批量条：只在标签都接好时渲染（[ModManageListUi.sortLabels] / [batchLabels] 非 null）。
 *
 * 排序切换只改 [ModManageListUi.sortKey]/[descending]，经 [ModManageListUi.onSortChange] 外提，
 * 不碰 [ModManageListUi.selection] —— 满足「切换排序保持勾选不丢」。批量启停把已算好的 id
 * 清单一次交给 [ModManageActions.onBatchToggle]，不是循环调单项 onToggle（那会 N 次重扫）。
 */
@Composable
internal fun ModManageListBar(
    text: SettingsStrings,
    listUi: ModManageListUi,
    visibleMods: List<InstalledMod>,
    actions: ModManageActions,
) {
    val sortLabels = listUi.sortLabels ?: return
    val batch = listUi.batchLabels
    val keys = ModListSorter.SortKey.entries
    SegmentedSwitcher(
        options = keys,
        selected = listUi.sortKey,
        labelOf = { key -> sortLabels.getOrElse(key.ordinal) { key.name } },
        onSelected = { key -> listUi.onSortChange(key, listUi.descending) },
        modifier = Modifier.padding(top = 6.dp),
    )
    // 方向按钮显示**当前方向**（升/降），不借用任何排序键标签——判据见 modSortDirectionLabel。
    val directionLabel = modSortDirectionLabel(listUi.directionLabels, listUi.descending)
    if (directionLabel != null) {
        TextButton(
            onClick = { listUi.onSortChange(listUi.sortKey, !listUi.descending) },
            colors = ShellButton.text(UiColors.TextMuted),
            modifier = Modifier.heightIn(min = ShellSpace.RowMinHeight),
        ) {
            Text(directionLabel, style = ShellType.Caption)
        }
    }
    val onBatchToggle = actions.onBatchToggle
    if (batch != null && onBatchToggle != null) {
        val visibleIds = visibleMods.map { it.packageId }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { listUi.onSelectionChange(listUi.selection.selectAll(visibleIds)) },
                colors = ShellButton.text(UiColors.TextMuted),
            ) { Text(batch.selectAll, style = ShellType.Caption) }
            TextButton(
                onClick = { listUi.onSelectionChange(listUi.selection.clear()) },
                colors = ShellButton.text(UiColors.TextMuted),
            ) { Text(batch.clear, style = ShellType.Caption) }
            TextButton(
                onClick = {
                    // 一次成批：只交「真正要改」的 id 清单，宿主一次写完、一次重扫。
                    onBatchToggle(listUi.selection.changesTo(visibleMods, target = true), true)
                },
                colors = ShellButton.text(UiColors.Accent),
            ) { Text(batch.enable, style = ShellType.Caption) }
            TextButton(
                onClick = {
                    onBatchToggle(listUi.selection.changesTo(visibleMods, target = false), false)
                },
                colors = ShellButton.text(UiColors.Accent),
            ) { Text(batch.disable, style = ShellType.Caption) }
        }
    }
}

/** 来源筛选档的三语文案：后三档复用详情页的来源标签，[ModManageSourceFilter.ALL] 单独一条。 */
internal fun modSourceFilterLabel(text: SettingsStrings, filter: ModManageSourceFilter): String =
    when (filter) {
        ModManageSourceFilter.ALL -> text.modManageFilterAll
        ModManageSourceFilter.BUILTIN -> text.modManageSourceBuiltin
        ModManageSourceFilter.DATA_PACKAGE -> text.modManageSourceData
        ModManageSourceFilter.IMPORTED -> text.modManageSourceImported
    }

/**
 * 单个 Mod 条目：标题行（点击展开详情）+ 启停开关；展开后追加详情与卸载入口。
 *
 * 展开态是行内 `remember`（key = packageId）：重扫列表不会把玩家展开的那条收回去，卸载/重装
 * 换了包名则自然重建。[version] 是版本读数（VS-1）：muted 小字显示该包声明的 API 版本与（仅在
 * 装载门真判过时）数据版本缺口；声明版本高于引擎时换一行 Warn 文案说清两侧版本号。
 * 缺依赖行（ModDX2-C）同区 Warn 色：前置包不在场是盘面静态事实，停用的包照标。
 */
@Composable
internal fun ModManageRow(
    text: SettingsStrings,
    mod: InstalledMod,
    failure: String?,
    version: ModVersionRow?,
    actions: ModManageActions,
    selected: Boolean? = null,
    onSelectionToggle: (() -> Unit)? = null,
) {
    var expanded by remember(mod.packageId) { mutableStateOf(false) }
    val pressSource = remember { MutableInteractionSource() }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        // 整行（读数 + 箭头）是一块热区，与口上包管理行同形：热区 ≥44dp、按下叠色，
        // 开关自己吃掉点按，点别处才展开/收起。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ShellSpace.RowMinHeight)
                .background(ShellPress.tint(pressSource, UiColors.Accent))
                .clickable(
                    interactionSource = pressSource,
                    indication = null,
                ) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected != null && onSelectionToggle != null) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onSelectionToggle() },
                    modifier = Modifier.heightIn(min = ShellSpace.RowMinHeight),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                ModManageRowInfo(text = text, mod = mod, failure = failure, version = version, actions = actions)
            }
            ExpandChevron(expanded = expanded, modifier = Modifier.padding(end = 8.dp))
            Switch(
                checked = mod.enabled,
                onCheckedChange = { enabled -> actions.onToggle(mod, enabled) },
                colors = SwitchDefaults.colors(uncheckedTrackColor = UiColors.CardAlt),
            )
        }
        ShellVisibility(
            visible = expanded,
            enter = ShellMotion.rowEnter(),
            exit = ShellMotion.rowExit(),
        ) {
            HorizontalDivider(
                color = UiColors.Border,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            ModManageDetails(text, mod, actions)
        }
    }
}

/** 行内读数（标题、来源、版本、代码态、缺依赖、装载失败、重装入入口），与开关同排。 */
@Composable
internal fun ModManageRowInfo(
    text: SettingsStrings,
    mod: InstalledMod,
    failure: String?,
    version: ModVersionRow?,
    actions: ModManageActions,
) {
    Text(mod.title, color = UiColors.Text, style = ShellType.Body)
    Text(modManageDetail(text, mod), color = UiColors.TextMuted, style = ShellType.Label)
    val versionLine = version?.let { modVersionLine(text, it) }
    if (versionLine != null) {
        Text(versionLine, color = UiColors.TextMuted, style = ShellType.Label)
    }
    // task-179：装了第三方代码却没生效时，在这一行就说清为什么（四态；没有代码产物
    // 整行不出，普通口上包不多一行噪音）。问题态用 Warn 色，与装载失败 / 缺依赖同色系。
    ModCodeStateRow(text = text, mod = mod, actions = actions)
    val incompatibleLine = version?.let { modVersionIncompatibleLine(text, it) }
    if (incompatibleLine != null) {
        Text(
            text = incompatibleLine,
            color = UiColors.Warn,
            style = ShellType.Label,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
    // 缺依赖体检（ModDX2-C）：盘面静态事实，不随启停变；与「上次启动时装载失败」
    // 分开报 —— 装完包没开游戏也能看到还差哪个前置（对标 LOOT/SMAPI 交互警告）。
    if (mod.missingRequires.isNotEmpty()) {
        Text(
            text = text.modMissingRequires(
                mod.missingRequires.joinToString(text.listSeparator),
            ),
            color = UiColors.Warn,
            style = ShellType.Label,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
    if (failure != null) ModManageFailureLine(text, mod.title, failure)
    // 回滚态重装入口（Lane DZ）：只对「内置载体 + 本会话装载失败」亮。
    // 点击只投递请求（下一回合边界由会话执行），不在这里碰会话引用。
    if (reinstallRetryable(mod.source, failure)) {
        ModReinstallRetryButton(text) { actions.onRetryInstall(mod) }
    }
}

/**
 * task-179：「代码」读数行（未开启 / 待信任 / 已启用 / 身份信息损坏）。
 *
 * 取数与判定都在 [ModCodeGateHint]（与装载侧同源），这里只负责一行小字；没有代码产物的包
 * 整行不出（[ModCodePackState] 为 null）。问题态用 Warn 色，已启用用次要色。
 */
@Composable
internal fun ModCodeStateRow(text: SettingsStrings, mod: InstalledMod, actions: ModManageActions) {
    val state = actions.codeState(mod) ?: return
    ModCodeDetailLine(text = modCodeStateLine(text, state), warn = state.hint != null)
}

/**
 * 「上次启动时装载失败」那行 Warn 小字（把行内空间让给重试入口；文案仍是 [SettingsStrings.modManageFailureLine]）。
 */
@Composable
internal fun ModManageFailureLine(text: SettingsStrings, modName: String, failure: String) {
    Text(
        text = text.modManageFailureLine(modName, failure),
        color = UiColors.Warn,
        style = ShellType.Label,
        modifier = Modifier.padding(top = 2.dp),
    )
}

/**
 * 回滚态重装的按钮（Lane DZ）：点击只把 packageId 投进设置 → 会话的数据队列
 * （[ModReinstallRequests]），真正的 `host.install` 在 VM 线程页边界执行。
 */
@Composable
internal fun ModReinstallRetryButton(text: SettingsStrings, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        colors = ShellButton.text(UiColors.Accent),
        modifier = Modifier.heightIn(min = ShellSpace.RowMinHeight),
    ) {
        Text(text.modManageRetryInstall, style = ShellType.Caption)
    }
}
