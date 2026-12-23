# eratk（eraTohoK 魔改版 11.06测试版）移植笔记

## 0. 一句话

语料根 `C:\game\eratk 魔改版 11.06测试版\strong eratk 2`（根下还套一层，`games.tsv` 的
`game_root` 必须写到 `strong eratk 2`）。档位 `em_ee_1824_v22`，1 份声明式补丁
（`compat/patches/01-goods-executed-str-reset.patch`），strict 编译 0 失败。

## 1. 2026-12-14 真机报错：「未定义的变量 MAX_CHARANAME_LENGTH」

**现象**（安卓端 1.0.1+2，首次进正片即中止本回合）：

```
脚本错误中止本回合: 未定义的变量 MAX_CHARANAME_LENGTH
```

**归因：引擎装载期折叠面缺 `STRLENS`（A3 档位能力，不是语料缺陷）**

- 语料声明：`ERB/VARIABLE.ERH:145`
  `#DIM CONST MAX_CHARANAME_LENGTH = STRLENS("スターサファイア") + 1`（使用点 118 个文件）。
- 原版**支持**：`StrlenMethod` 构造器 `CanRestructure = true`
  （`reference/emuera-cs/MinorShift.Emuera.GameData.Function/FunctionMethodCreator.cs:5260-5266`），
  `GetIntValue` = `LangManager.GetStrlenLang(s)`（`:5268-5271`）⇒ 装载期
  `ReduceArguments(...).Restructure` 折成 `SingleLongTerm`，常量正常注册
  （`UserDefinedVariableData.cs:375-417`）。所以 PC 侧从来不出错。
- 移植侧**缺支**：`PureStaticDimFunctionFolder` 只接了
  `VARSIZE / POWER / COLOR_FROMNAME / GETNUM / STRLENSU / GETDEFCOLOR / GETDEFBGCOLOR /
  GETFOCUSCOLOR`（int）与 `UNICODE / GETLINESTR`（str），**没有 `STRLENS`**
  ⇒ 初值折不出 ⇒ `#DIM CONST` 整条不注册 ⇒ 运行到名字显示就抛
  `CodeEE("未定义的变量 MAX_CHARANAME_LENGTH")`。
- 编译期只有一条 level 2 告警，不进成败判定，所以出包读数一直「0 失败」：
  `VARIABLE.ERH:144 #DIM 解析失败（level 2）: 的常量表达式含函数调用 STRLENS(...)，不是编译期常量`。

**同一根因的第二处现场（更隐蔽，会导致技能界面崩）**

`ERB/SKILLS/SKILL.ERH:12` `#DIM CONST SKILL_GENRE_NUM = VARSIZE("SKILL_GENRE_ENG")`
—— `VARSIZE` 本身在折叠面里，但 `#DIM CONST` 的**常量表**（`sizeConsts`）当时不接折叠面，
所以 `SKILL_GENRE_NUM` 也进不了表；于是引用它的 9 条私有 `#DIM` 整条消失：

```
R_CHARA/CHILD.ERB:553          #DIM スキルNO群, SKILL_GENRE_NUM, MAX_SKILL_SLOT * 2
R_CHARA/CHILD.ERB:553          #DIM スキルID群, …
R_CHARA/CHILD.ERB:553          #DIM スキルレベル群, …
R_CHARA/CHILD.ERB:553          #DIM スキル数, SKILL_GENRE_NUM
R_CHARA/RANDOM_CHARA.ERB:749   #DIM スキルID群 / スキルレベル群 / スキル数
SYSTEM/PASS_CHARA/PASS_CHARA.ERB:933  #DIM SKILL_ID_SLOT保存 / SKILL_NO_SLOT保存
```

侧车 `private-dims` 里查不到这 9 条（`grep スキルNO群 program.meta` = 0 命中）⇒ 运行期
变量池里根本没有它们 ⇒ 技能界面一开就「未定义的变量 スキルNO群」。
**eraFGOK 同形**（`ERB/R_CHARA/CHILD.ERB:523`，技能名是中文「技能NO群」，同样 9 条）。
**eraFL 也同形**（`ERB/SKILLS/SKILL.ERH:21-22` 两条 VARSIZE 型 ERH 常量），
同样少 9 条；这一点是补 Rust 腿时由 erafl 双跑对拍才发现的（见下）。

**修法（引擎侧，两处，都不改语料）**

1. `core-vm` `PureStaticDimFunctionFolder` 补 `STRLENS` 分支，语义走运行期同一个
   `LangCodec.strlen`（纯 ASCII 取 UTF-16 长度，否则取**界面语言码页**字节数，
   spec: `LangManager.cs:15-22`）。码页经 `DimFunctionFolders.pureStatic(langCodepage = …)`
   注入：erbcc 从 `emuera.config` 覆盖表取（`langCodepageOf`），运行期 `GameSession`
   取同一份，缺省 932 = 原版出厂 `UseLanguage.JAPANESE`。
2. **解析面**常量表接上折叠面：`com.erbcc.bridge.sizeConsts(macros, dimConsts, folder)` /
   `labelTableSizeConsts(…, folder)` 新增可选 `folder`，`CorpusCompile` 用它算出
   `resolveConsts` 喂给 `collectPrivateDims` 与 `buildFuncDims`。
   侧车 `constants` 段**保持无折叠面口径**（两腿在这份表上仍逐字节同解；运行期 `install`
   会按 `global-dim` 原文带折叠面重解析，种子少一条不影响正确性）。
3. **Rust 腿同步补齐**（否则对拍闸必红，且用 Rust 腿出的包继续缺这 9 条）：
   `ms932.rs` 新增按码页计字节的 `strlen_lang`（932/936/949/950，不可映射按替换字符 1 字节，
   非 BMP 按 Java 代理对两半各 1 字节）；`DimCtx` 增 `lang_codepage`（从 `emuera.config`
   的 `UseLanguage` 读，口径同 `LangCodec.fromConfig`）；折叠器补 `STRLENS`/`STRLENSU`；
   `size_consts(..., folder)` 增可选折叠面，主流程另算 `resolve_consts` 只喂
   `parse_private_dim`，侧车 `constants` 仍沿用无折叠面的 `consts`。

**读数（修复后，同一语料 + 同一份补丁）**

| 项 | 修前 | 修后 |
|---|---|---|
| `#DIM` 解析告警 | 19 条 | **0 条** |
| 布局面丢弃 | 9 条 | **0 条** |
| 侧车 `private-dims` | 40,316 | **40,325**（+9） |
| 侧车 `constants` | 1,941 | 1,941（**不变**，Rust 腿口径未动） |
| `program.erbc` | 100,925,579 B | 100,925,579 B（**不变**：布局不参与发射） |
| 编译 | 3122 文件 / 19436 切片 / 失败 0 | 同 |

**Rust 腿补齐后对拍登记的处理**：eraFL 是登记表里唯一受影响的款（它也有
`SKILL_MAJOR_GENRE_NUM` / `SKILL_GENRE_NUM` 两条 VARSIZE 型 ERH 常量）。双跑复验：

| 件 | 修前 | 修后 |
|---|---|---|
| `program.erbc` | 35,182,840 B | 不变（sha `70d3b5f9…`） |
| `program.meta` | 6,214,524 B / `dc2f749f…` | **6,215,242 B / `64764874…`**（+718 B = 9 条私有 dim） |
| `program.stmt.idx` | 558,104 B | 不变（sha `ea27f4ec…`） |

两腿四件逐字节相等（`parity_audit --only erafl --dual`），据此把 `batch/rust-parity.tsv`
的 erafl 行重钉；其余 6 款登记 sha **零漂移**，`eraTW` 红线三件
（`b4fc959b` / `37865257` / `10889c63`）也逐字节相等。

**其它款的覆盖面（2026-12-14 全语料重扫，按 `#DIM CONST = 可折函数` 的实际命中）**

- 同类形态：`eratk` / `eraFGOK` / `eraFL`（两条 VARSIZE 常量 + 一条 STRLENS）；
  `erainschool`（仅 `MAX_CHARANAME_LENGTH = STRLENS(...)`，全局常量）；
  `eratwmaou` / `eratwt4`（`COLOR_FROMNAME`）、`eratohoreverse-r9a`（`GETNUM`）。
- `erainschool` 只有全局常量，两腿折叠后都注册，侧车不变；
  `eraawt` 的 474 条命中绝大多数是注释/`CALL` 里的 `GETNUM`，不是 `#DIM CONST` 声明。
- 因此本次改动**并非**只影响两款；此前「eraFL 侧车逐字节不变」的判断是错的，已由
  eraFL 双跑实测纠正。尚未重出的包（eraFL / eraFGOK / erainschool）登记为待重出。

**遗留（登记，不阻塞）**

- 原版有 **75 个**装载期可折函数（`specs/foldable-functions.tsv`，从
  `FunctionMethodCreator.cs` 的 `CanRestructure = true|isDef` + 注册表生成），
  移植只实现 11 支（`supported` 行）：int 9 支 + str 2 支。其余 64 支标为 `spec-gap`，
  两侧测试都断言它们**折不出**，杜绝「悄悄碰巧支持」与漏登记。当前 18 款语料的
  `#DIM` 行只命中这 11 支，零静默丢。
- `STRLENS` 的 Rust 实现用 `encoding_rs` 做真码页字节数；`fold_oracle.rs` 里那份
  「半角形=1 / 其余 BMP=2」只作为**测试侧独立复算**保留，不参与编译产物。
- 下面这些是 2026-12-14 第二轮「同源化」修掉的**根因**（不再是遗留）：
  Rust 补 `COLOR_FROMNAME` / `GETDEFBGCOLOR` / `GETFOCUSCOLOR` / `UNICODE` /
  `GETLINESTR`；`GETNUM` 补 ERD 二跳与 -1 回落；`VARSIZE` 去掉越界回落第 0 维；
  `POWER` 溢出不再饱和；三个取色函数只收空实参；字符串常量折叠接折叠面；
  `STRLENS(GETLINESTR("="))` 嵌套实参可折（eramegaten 两处现场）；
  所有配置读取统一走 `config::chain_value` 三层链（原先各写一份只读 `emuera.config`）。

## 2. 2026-12-14 出包与实跑收口

- **新包**：`out/eratk/eratk-1.0.3+4-4d70cce-dirty-full-151807e3.apk`
  （248,245,726 B / sha `151807e3…`）。`build_all.py --only eratk` 全链 PASS，
  编译 3122 文件 / 19436 切片 / 失败 0 / 解析失败 0，档位 `em_ee_1824_v22`（Rust 腿未登记
  对拍 ⇒ fail-closed 回退 Kotlin）。
- **包内核对**：`assets/erbc.v1/program.meta` 10,725,908 B / `private-dim` **40,325**；
  9 条技能私有变量全在（`スキルNO群` `6,10`、`スキルレベル群` `6,60`、`SKILL_ID_SLOT保存`
  `6,5` …），`const` 1,941 不变，`program.erbc` 100,925,579 B 不变。
- **模拟器实跑**：`smoke2.ps1 -Ids eratk`（AVD `eratw_api34`）`pass=True`；首屏说明页 →
  难度选择 → 选 `1` 进正片 → 「继续 ▶」推进均成功。`red_word_hits=[]`，
  即玩家屏那句 `脚本错误中止本回合: 未定义的变量 MAX_CHARANAME_LENGTH` **不再出现**；
  `fatal_app=0 / fatal_foreign=0`。证据 `out/emulator-smoke2/eratk.json`、`shots/`、`logs/`。
- **环境备注**：本机 Gradle daemon 常驻可达 2.9–3.1 GiB，模拟器再占 3 GiB；
  eraTW 红线（关缓存全量重编）与大包构建会因此偶发 `memory allocation … failed`
  / pack 段无输出退出。停掉 java 守护进程与模拟器、可用物理内存回到 ~8 GiB 后稳定通过。
- **构建目录保留**：出包时被替换下来的暂存/资产目录只改名、未删除：
  `build/compat-staging/eratk-pre-foldfix-20261214`、`eratk-attempt-20261214-1215`、
  `eratk-attempt-20261214-1219`，以及 `app/build/generated/gameAssets-pre-foldfix-20261214`、
  `app/build/intermediates/assets-pre-foldfix-20261214`（均为 junction + 硬链接镜像，不占大空间）。

## 3. 2026-12-14 第二轮：同源化收口（不出新补丁，只改引擎）

- `Kotera/specs/foldable-functions.tsv`（原版 75 支可折函数的权威清单，标
  `supported` 11 / `spec-gap` 64）与 `specs/color-names.tsv`（140 项色名）成为两侧共同真源。
  Kotlin `FoldSpecCoverageTest`、Rust `fold_spec_coverage`、`DumpFoldTest` 都读同一份表，
  「漏接一支 / 多接一支 / 清单改了没同步实现」必红。
- Rust 补齐 5 支缺支、修 4 处语义不对等（GETNUM ERD/-1、VARSIZE 越界回落、POWER 饱和、
  取色函数多收实参）、字符串常量折叠接折叠面、字符串实参支持拼接与嵌套
  （`STRLENS(GETLINESTR("="))` 在 eramegaten 两处现场）；配置读取统一走 `config::chain_value`
  三层链。
- **红线漂移的正确处理**：补完 COLOR_FROMNAME 后 eraTW meta +38 B（`LIST_COLOR_DEFAULT`
  从无到有）。根因不是基线过期，而是 Rust 的 `folder=None` 口径里不需要 ctx 的函数仍会折。
  已在两个求值入口加统一闸，**红线三件恢复逐字节相等，基线文件未改**。
- 全部修复完成后的最终验证：Rust 350 库测试 / 18 对拍档测试、Kotlin 两份清单测试、
  `parity_audit.py` 7 行、`gates.py` 三步全绿。

## 4. 2026-12-14 标题页背景图整张不出现（`Title1_v3`）

**现象**：安卓端进标题页（`SYSTEM_TITLE`）只有文字与按钮，`Title1_v3` 那张整屏插画
一条命令都不产生。PC 侧正常。

**归因：整页图的行锚点被推出绘制窗口**

- 语料 `ERB/SYSTEM/NEWGAME.ERB:15`：
  `HTML_PRINT "<p align='center'><img src='Title1_v3' height='4200' width='7150' ypos='0'>"`。
  裸数字是**百分比**：`4200% × 41px 生效字号 = 1722px`（≈42 排 @43px 行高），
  `7150% ≈ 2932px` 宽；整页 45 排，图锚点在第 2 排。
- PC 窗口 50 排 ⇒ 锚行在窗口内 ⇒ 图按行序先落笔、后续文字盖在上面（"画在文字下层"）。
- 安卓窗口只有 27–34 排 ⇒ 锚行落到窗口上方 ⇒ `visibleRows()` 不含它 ⇒ 零命令。

**修法（引擎侧，不动语料）：绘制窗口按图形溢出量自适应上扩**

- `ConsoleAdapter.drawExtraAbove(...)` 扫 `hitTop` 之上最多 64 排，判据
  `yOffsetPx + heightPx > (hitTop - r) × lineHeightPx`；上界 `MAX_DRAW_EXTRA_ABOVE = 64`
  同时是扫描上界（更远的锚行按原版「不画」）。缺省仍是 `DRAW_EXTRA_ABOVE = 1`。
- `ConsoleScreen` 把行高接进这里（`updateRowMetrics`），并把显示列表容量改成
  `heightLines + DRAW_WINDOW_SLACK`。
- `RowLayout.plan(..., extraRows = n)`：表头几排按整行高往上外推、**不参与压缩分配**，
  可见区像素布局与不扩时逐值相同。
- `CanvasConsoleView.drawTextPasses` 新增**第 0 趟**：整排落在 `paddingTop` 以上的行先铺
  （背景图在文字下），`drawCmd` 的可见性闸改判 `graphicSpillsIntoViewport`。
  这一步是关键——只把锚行塞回窗口会把 1722px 的图归进 `escapesLine` 第二趟，
  图会盖住整页菜单（比「图不见」更糟）。

**读数**

| 项 | 修前 | 修后 |
|---|---|---|
| Kotera `:render` 测试 | 1403 | **1411**（新增 `ConsoleAdapterDrawExtraAboveTest` 6 例 + `RowLayoutTest` 2 例），0 失败 |
| `:render-canvas` 单测 | — | 159 通过（`CanvasLiveReflowTest` 容量断言改跟 `DRAW_WINDOW_SLACK`） |
| `:app` 单测 | — | 通过 |
| 新包 | 1.0.3+4 | `out/eratk/eratk-1.0.4+5-4d70cce-dirty-full-c402341b.apk`（248,248,844 B） |

**模拟器实跑**（AVD `eratw_api34`、`-no-window`，`pass` 判据含 pid 存活与 fatal=0）

- 标题页：`shots/eratk-fix1-b.png` / `eratk-fix1-d.png`（两次冷启动逐字节同尺寸 ⇒ 渲染稳定）。
  `Title1_v3` 铺满可视区，`喚く狂人 Ver1.29.5` 版本行、`┏━┓` 框与四个按钮全部压在图上，
  `Title_K`（1200%⇒492px）在画面上缘露出下半截（45 排页在 27 排窗口里本来就被裁）。
- 交互：点 `[重新開始]` → 剧本选择页（`eratk-fix1-c1.png`），该页的整页图（摊开的书）
  同样从「全黑」变成正常铺底，文字在其上 ⇒ 命中同一根因的第二处现场。
- `logcat` 无 `FATAL EXCEPTION`，pid 存活。

## 5. 2026-12-14 第三轮：整页适配（字号跟着语料窗口行数走）+ 整页图不进溢出趟

**现象**（用户报「图片过大 ⇒ 部分图片看不到、显示错位」，并给了 PC 三张基准图：
标题页 / 剧本选择页 / 势力地图）

- 修前真机读数 `rebuildScreen rows=33 cols=136 lineH=32 font=32 contentH=1080`：
  语料窗口 171 列 × 49 排（`emuera.config`：1600×900、字号 18、行高 18），端口只有
  136 列 × 33 排 ⇒ **45 排的标题页被切**（上沿与 `ERATOHOK` logo 只剩半截）、
  **136 列比 171 列少 35 列** ⇒ 剧本选择页右栏文字被右侧快捷浮层压住。
  两条抱怨同一个根因：**字号没跟行数走**（列数守护反推出 32px）。

**修法一（整页适配）**

- `ScreenLayout.resolve(..., fitGameRows)`：算出字号后、列数守护**之前**插「2.5 整页适配」：
  `byRows = heightPx / (fitGameRows × ratio)` 递减复核（`rowsFor` 与实际解算逐值同形），
  只压不抬。eratk 取 `fitGameRows = 49` ⇒ 字号 32→22，**49 排 × 170 列**。
- 行数从 `emuera.config` 的窗口高推：`GameHost.applyBootFontMetrics` 里
  `(effective.windowY - lineHeight) / fontSize`，由 `ports/eratk/profile.json` 的
  `"fitWindow": true` 开关（`ShellBrand.fitGameWindow`；eratw 线缺省关，零干扰）。

**修法二（层序）：整页图不能当「溢出部件」铺在文字之后**

- 整页适配后图完整了，但**版本行与四个画布按钮被图盖住**：`drawTextPasses` 第二趟按
  `GraphicGeometry.escapesLine`（纵盒越出自己那一行 ⇒ 溢出部件）把这张 924px ≈ 43 排的图
  排到所有文字之后。
- 原版判据不在「行盒」上：`ConsoleEscapedParts.GetPartsInRange:128` 只收**锚行落在可视
  行区间之外**的部件，且 `EmueraConsole.cs:1858-1872` 那些行是**先**铺、可见文字在后
  ⇒ PC 上整页图在文字之下。
- 端口不整体翻（第二趟是 eratw「历史里的动图被文本覆盖」那笔修复的支点），只加一刀：
  `GraphicGeometry.isPageBackdrop`（纵盒 ≥ 画布高 × 0.5 的位图段）⇒ **留在第一趟按行序铺**。
  语料两簇分得很开：eratk 整页图 ≈ 0.86 屏，eratw 口上图/按钮图 < 0.2 屏。
  `InkPainter`（桌面预览）接同一判据。

**读数**

| 项 | 修前 | 修后 |
|---|---|---|
| 真机版面 | 33 排 × 136 列 / 字号 32 | **49 排 × 170 列 / 字号 22** |
| Kotera `:render` 测试 | 1411 | **1415**（`ScreenLayoutTest` +4、`AnimeEscapePaintOrderTest` +3，0 失败） |
| 新包 | 1.0.4+5 | `out/eratk/eratk-1.0.6+7-*.apk` |

**未做**：erten / eramaker 线未回验 `isPageBackdrop` 的影响面（判据只在「≥ 半屏」时生效，
那类图在任何一条线上本来就是铺底图）。

## 6. 2026-12-15 正式包 1.0.8+9

- 出包：`python batch/build_all.py --only eratk` → PASS（365 s），
  `out/eratk/eratk-1.0.8+9-f2901fe-dirty-full-459fbc0a.apk`（248,250,410 B，
  sha256 `459fbc0aebac088b66f7a97d2b99925ebddff5f47ac97e2e42720237597f1e21`）。
- 体检：1479 条目 · 本地头全有效 · `resources.arsc` STORED+4B 对齐 · v2 签名块在位 ·
  签名章 `CN=eratw-android-port` 与 `PINNED_RELEASE_SHA256` 一致。上报按第三方通道惯例
  `--offline`（这类包只作内测/分发，不回传崩溃）。
- 实跑：AVD `eratw_api34` 冷启动 `rows=49 cols=170 lineH=22.0 font=22.0`，标题页整页图
  + 版本行 + 四按钮全部正确、右栏缺省收起，无 `FATAL EXCEPTION`。
- 分发：dufs（`http://192.168.0.122:5000/`）根目录已放同名包 +
  `【安卓移植】eratk魔改版11.06 v1.0.8.apk` 别名，各带 `.sha256.txt`。
- 排障留痕（下一轮别再踩）：本轮前两次出包都倒在 `:tools:erbcc:compileCorpus` 的
  `NoClassDefFoundError` / `Could not close incremental caches`。根因是**两个 build_all
  并发**（另一路在出 eratohorse-r9a）+ Kotlin 增量缓存被写坏：`core-vm/build/classes/kotlin/main`
  整目录消失、`build/kotlin/compileKotlin/.../lookups.tab` 报 registration 冲突。
  处置 = `gradlew --stop` + 删掉所有 `build/kotlin` 缓存 + `:core-vm:jar --rerun-tasks`，
  并且**等另一路出完包再开工**（本轮 23:57 起独占、365 s 一次过）。

## 7. 2026-12-15 崩溃「未定义的变量 スキルID群」= 同版号两代产物

**症状**：玩家报错页「脚本错误中止本回合：未定义的变量 スキルID群（RANDOM_CHARA_SKILL_SETTING 行 759）」。

**先否掉的两条错判**（留痕，免得下一轮再走一遍）

- 「装载期把该函数的私有 `#DIM` 整条丢了」——判据用的 `Kotera/tools/erbcc/build/erbc-out/erbc.v1/program.meta`
  是别的语料构建覆盖后的残留（9148 labels / 1563 private-dim），不是 eratk 的。
  从出厂 APK 里抽 `assets/erbc.v1/program.meta`（10,725,908 B，19,438 labels / 40,325 private-dim）核对：
  `private-dim "RANDOM_CHARA_SKILL_SETTING" "スキルID群" … 6,60` **在**，该函数 8 条私有 dim 全在。
- 「引擎/语料有错」——`tools/vmdbg` 在桌面 JVM 上直接 `call RANDOM_CHARA_SKILL_SETTING`（3417 steps）与
  `call CREATE_RANDOM_CHARA`（11937 steps）**都 PASS**。同一份产物在 JVM 上干净 ⇒ 盘上跑的不是这一代产物。

**真根因**：`GameAssetInstaller` 对**压缩**条目（`program.erbc` 100,925,579 → 16,918,529、`program.meta`
10,725,908 → 1,065,611，都是 DEFLATE）拿不到解压后字节数，判「要不要重拷」只能靠
`update/data-version.txt` 的版本号 —— **同版非零即跳过**（`compressedPairStale`）。12-14～15 期间有多路
并发以同一个 `1.0.8+9` 出过 eratk ⇒ 玩家从 A 包升 B 包时版本号没变，解包器判「同版、已在位」跳过，
盘上留着**上一代** `program.meta`；而 12-14 的折叠面修复只动侧车不动 `program.erbc`（两代 erbc 逐字节相同，
sha `a9d35009…`），旧侧车缺的九条技能私有 `#DIM` 一路活到 `RANDOM_CHARA_SKILL_SETTING` 才炸。

**处置**（新增 `platform/.../storage/ArtifactProvenance.kt` + `LoadPipeline.verifyArtifactProvenance`）

- 不看版本号，只看**内容**：随包 meta 的 SHA-256 ≠ 盘上 meta 的 SHA-256 ⇒ 判「异代」，把 `erbc.v1` 四个
  条目（`program.erbc` / `program.meta` / `program.stmt.idx` / `manifest.txt`）**整对**重装。
- 事务化：先写 `*.repair`，核对 erbc 实测 sha 与侧车声明 `program-sha256` 相符，再逐个 `ATOMIC_MOVE` 就位；
  任一步失败删中间文件、盘上原样不动。自愈失败只落日志，不改失败态。
- 稳态零读盘：判定结果按「versionCode + APK `lastUpdateTime`(bundleStamp) + 盘上 meta 字节数与 mtime +
  随包 meta sha」缓存在 `update/artifact-provenance.txt`。
- `needsCheck(diskDataVersion, bundledVersionCode)`：盘上比随包**新**（OTA 数据包/差量包）时不插手，与
  解包器让位档同方向。
- 出包侧顺带双保险：本轮起每版都 **bump versionCode**（1.0.9+10），老安装「盘上版本落后 ⇒ 一律重拷」。

**报错页**：三处出口（`ShellUi.FailureOverlay` / `CrashScreenActivity.buildContent` /
`MainActivity` 失败屏快照）在「版本 x.y.z (build n)」**上面**加了一行当前游戏名
（`ShellBrand.gameName` ← `R.string.shell_game_name` ← `ports/eratk/profile.json` 的 `gameName`），
多款移植包同屏分发时不再混淆。

**分发新规**：dufs 只放 APK，**不再上传 `.sha256.txt`**；每次出包顺手删掉该游戏的老包。
## 8. 2026-12-15 正式包 1.0.9+10

- 出包：`python batch/build_all.py --only eratk` → PASS（447 s），
  `out/eratk/eratk-1.0.9+10-81f0ac1-dirty-full-f6cefe67.apk`（248,257,429 B，
  sha256 `f6cefe67c180d23fd4278935b984c803fa56b62f3fb2001ed56f4e7f3df612a0`）。
- 体检：`program_sha256_match=true`（`a9d35009…` 声明=实测）、`bytes_config_match=true`、冒烟 pass。
- 实跑（AVD `eratw_api34`，覆盖安装）：冷启动 `rows=49 cols=170 lineH=22.0 font=22.0`，标题页整页图 +
  版本三行 + 四按钮全部正确、右栏缺省收起、无 `FATAL EXCEPTION`。
- **自愈实测**：手动把盘上 `program.meta` 末字节改掉（sha `2e945ba3…` ≠ 随包 `b6f65ef0…`）→ 重启，
  日志 `产物自愈完成：产物对已按随包重装（4 个文件 108 MiB）`，盘上 sha 回到 `b6f65ef0…`；
  再启一次 `产物核对通过：随包=b6f65ef0 盘上=b6f65ef0`、`update/artifact-provenance.txt` 落盘后不再动盘。
  §7 的病根由此闭环（旧安装不必卸载重装）。
- 分发：dufs 只留 `eratk-1.0.9+10-81f0ac1-dirty-full-f6cefe67.apk` + 别名
  `【安卓移植】eratk魔改版11.06 v1.0.9.apk`；1.0.8+9 两份老包已删；**不上传 `.sha256.txt`**。

## 9. 2026-12-17 字体：每游戏默认字体（SHELL-PROFILE `defaultFont`）+ UmePlus Gothic

玩家反馈：tk 的地图按 MS Gothic 的「全角=2×半角」格宽排布，apk 里换了别的字体会错位，
而且当时没有选项改回来；希望加字体并在设置页提示「尽量只用这两个」。

- **任务 1（通用能力）**：`profile.json` 新增可选字段 `defaultFont`（登记族名或 id）。
  `devtools/shell_profile.py` 投影 `-PeratwDefaultFont` → `app/build.gradle.kts`
  `resValue("string", "shell_default_font", …)` → `ShellBrand.defaultFont(context)` →
  `EratwApplication.onCreate` 调 `BundledFontFamilies.setDefaultFamilyOverride(...)`
  （早于任何界面/渲染尺/宽度缓存）。之后：空名 / 未知名 / **PC 原版字体别名**
  （`ＭＳ ゴシック`、`黑体`、`SimHei`…）一律落「本游戏的默认族」，`SELECTABLE` 首项
  跟着走。未配 `defaultFont` 的包（eraTW 线）= 内建 Sarasa Mono SC，逐字不变。
- **任务 2（tk）**：新增随包族 **UmePlus Gothic**（`id = umeplus`，`fonts/umeplus-gothic-subset.ttf`
  + `umeplus-gothic-advance.txt`，`LICENSE-UmePlus.txt`）：Debian `fonts-umeplus` 20180604 的
  `umeplus-gothic.ttf` 子集，梅フォント/M+ 许可（明文允许再配布/商用/修改）；实测 upem 4096，
  advance 只有 4096 / 2048 两种 ⇒ **严格 1:2**；种类覆盖 5781/7956 = 72.66%，缺字由
  `UmePlus Gothic → Sarasa → Unifont` 兜住。`ports/eratk/profile.json` 配
  `"defaultFont": "UmePlus Gothic"` ⇒ 语料 `emuera.config` 的 `フォント名:ＭＳ ゴシック`
  折到 UmePlus Gothic；设置页字体卡顶部加三语提醒（`SettingsStrings.fontGameDefaultHint`，
  颜色 `UiColors.Warn`）：「…建议尽量只用默认字体 {0}，换成其他字体可能导致地图错位」。
- **为什么没有随包 MS Gothic**：`msgothic.ttc` 的 name ID 13 明令不得再分发，仓内
  `Kotera/tools/fontsubset/build_font_pack.py` 的 `guard_source`（`DENIED_SOURCE_HINTS`）
  一直硬拒 `msgothic`；UmePlus Gothic 是它的同格宽合法替身。若哪天拿到可再分发的
  MS Gothic 授权，加进 `CANDIDATES` + `BundledFontFamilies` 后再改 `defaultFont` 即可。
- 本轮**未出包**（用户明确「无需出包」）：1.0.9+10 / dufs 上的包不动。
  下次出包时 `profile.json` 的 `defaultFont` 会随 `-PeratwDefaultFont` 进包。

## 10. 2026-12-19 拉最新代码重出 1.0.10+11（首次带上默认字体族）

- 拉取父仓 `e965ef7`（含 eraqueenaplus 10–12 号修复；Kotera 子模块指向 `fffa691`）。
- 按 `em_ee_1824_v22` Kotlin 腿重出：`out/eratk/eratk-1.0.10+11-e965ef7-full-b2fd746b.apk`
  （250,047,507 B / 238.5 MiB，clean 树）。`validate_port --port eratk` 8/8 PASS
  （含 01 号声明式补丁 pristine 预演、随包语料哈希 `c4a5d5374d4d` 一致、内置冒烟 pass）。
- 本包开始随 `profile.json` 的 `"defaultFont": "UmePlus Gothic"` 进包（§9 的字体修复首次随包发布）。

## 11. 2026-12-23 作者 12.21 v2 + 12.22 修复包合并，重出 1.0.11+12

- 语料更新：`eratk 魔改 测试版12.21 v2.7z`（作者新版，8301 文件 / 392.6 MB，随包引擎
  Emuera.NET 1824+v22+EMv18+EEv57）覆盖 `C:\game\eratk 魔改版 11.06测试版\strong eratk 2`，
  再叠加 `12.22修复包_10号剧本邻接势力越界.zip` 的 `ERB/SLG/SCENARIO/SCENARIO10.ERB`
  （`@EventMessage_10` 三处 `IS_COUNTRY(GET_COUNTRY_FROM_BOSS_NAME(...))` 前置守卫，修邻接势力
  被灭后下标 `-1` 越界；修复说明一并放入语料根 `12.22修复说明.txt`）。
- 唯一适配补丁 `01-goods-executed-str-reset.patch` 上下文随新语料下移 8 行：hunk
  `@@ -58,7 +58,7 @@` → `@@ -66,7 +66,7 @@`（目标行新侧 `NEWLOOP_Protectorate.ERB:70`，
  同文件新增 `HAVE_GOODS_EXECUTED` 数值数组，不受影响）；`compat.yaml` 的 anchor 同步更新。
- 出包：`out/eratk/eratk-1.0.11+12-097ad1d-dirty-full-acb35ad9.apk`
  （311,591,515 B / 297.2 MiB）。`validate_port --port eratk` 8/8 PASS：
  补丁 fuzz=0、语料哈希 `609eb7f10534`（3548 文件 / 68.1 MB）出包前后一致、内置冒烟 pass。
- dufs 分发：只保留一个用户可见包，命名严格遵循 `【安卓直装】游戏名 v版本号.apk` →
  `【安卓直装】eratk魔改版11.06 v1.0.11.apk`（删除旧 1.0.10 与中间技术名副本；不放 sha）。

## 12. 2026-12-23 名称修正为 12.21 v2，修首页标题图只露底边

- **名称**：12.21 语料实际已进包，但 `profile.json` 四个名称字段仍是 `eratk魔改版11.06`，
  桌面/包内 label 与 dufs 文件名都显示旧版号。统一改为 `eratk魔改版12.21 v2`，版本账本
  key 与 `batch/games.tsv` 展示名同步迁移；新包 `1.0.12+13`（`application-label` 实测
  `eratk魔改版12.21 v2`）。
- **标题图 bug（玩家报「首页图片大小有问题」）**：12.21 的 `NEWGAME.ERB:35` 改用单张
  `<img src='标题' height='4230' width='7200' ypos='-2300'>`（生效字号 22 ⇒ 1584×930、
  yOffset=-506），靠前面 23 行空行把图顶顶到屏顶。两处旧假设把它打坏：
  1. `ImageBandMerge.collapseOversizedImage` 把 930 高的图按块高预算 648 等比缩成 1104×648，
     却保留 yOffset=-506 ⇒ 图顶仍在屏外，只剩底部约 100px 一条。现加守卫：带 `ypos`
     偏移（`yOffsetPx != 0`）的单图/横带都不参与合并与塌缩（其占位靠锚行之前的空行）。
  2. `GraphicGeometry.isPageBackdrop` 用图底相对锚行 `yOffset+height` 判整页背景，
     12.21 只有 424px < 半屏 540 ⇒ 被当溢出部件铺在文字之后，整张图盖住菜单。改为按
     图自身高 `heightPx` 判定（930/1080 ≈ 0.86 屏）。两处均补单测。
- **验证**：模拟器 API34（2400×1080，density 420）干净安装 `1.0.12+13`，标题图 1584×930
  完整铺满上部、版本/菜单文字正确叠在图上方，与桌面版布局一致；`ImageBandMergeTest`、
  `AnimeEscapePaintOrderTest` 绿。
- **出包**：`out/eratk/eratk-1.0.12+13-3157726-dirty-full-e9c88a08.apk`
  （311,591,311 B / 297.2 MiB，sha256 `e9c88a08…`，v2 签名钉值一致，smoke pass）。
  dufs 只保留 `【安卓直装】eratk魔改版12.21 v2 v1.0.12.apk`，删除旧 1.0.11 包，不上传 sha。