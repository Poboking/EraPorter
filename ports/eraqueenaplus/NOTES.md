# eraqueenaplus（eraQueenA+ 人外扩展版）适配笔记

## 语料根

- 现行语料根：`C:\game\eraQueenA+人外扩展版`（`eraqueenaplus` 0.44 汉化魔改 by 失格菌 / 人外拓展版 2021.11）。
- 旧根 `C:\game\eraQueenA+` 与新根逐文件比对（`\r\n`→`\n` 归一后）内容完全一致：525 个 ERB/ERH
  与 318 CSV、65 resources、9 資料、exe 同一 sha256；差异仅为换行（旧 CRLF / 新 LF+UTF-8 BOM）、
  README 文案，以及新根多出 `font/Saitamaar.ttf`。
- 目录名带 `+` 与中文：`batch/games.tsv` 的 `game_root` 按原名登记；Rust 编译腿的排序键表按语料路径
  hash 分目录（`build/erbcc-rs-data/<hash>`），`batch/build_all.py` 会自动 `dump-load-order` 生成。

## 编译/运行核对（2026-12-17）

- Rust 腿（`erbcc.exe compile --engine-profile v24_1824`）产物三件 sha 与旧目录完全一致：
  `program.erbc 0e2b32ad…` / `program.meta d7991338…` / `program.stmt.idx 74a44117…`（与
  `docs/RUST-CHAIN.md` 的 `eraQueenA+（v24_1824）` 登记值一致）。
- 桌面 vmdbg：按「标题 → 新的猎物 → START → 主角设定 → 难度 → 跳过开场 → 不看教程」配方可落到
  第 1 日商店锚点 `Shop_WaitInput`；`explore` 未报红字/缺函数。
- 模拟器（eratw_api34）实装真 APK：标题页 → 主角设定（含 `INPUTS` 姓名输入）→ 开场剧情（`继续 ▶` 翻页）
  → 第 1 日主界面（店主 AB / 所持金 $3000 / 13 项可点），无 FATAL、无红字。
- 口径注意：`profile.json` 的 `gameName`/`appLabel` 已改为 `eraQueenA+人外扩展版`，便于与旧
  `eraQueenA+` 区分；`applicationId` 仍为 `com.eraporter.eraqueena`（同一游戏的升级包）。

## 图片显示修复（2026-12-18）

- 症状：标题图顶部被裁、人物简介立绘整体偏上。对照桌面版 Emuera（字号 17 / 行高 20）确认。
- 根因：Kotera `HtmlRunFlatten.emitImage` 把 `HTML_PRINT <img>` 的百分比 `ypos` 按设备行高
  （38px）折算，原版 `ConsoleImagePart.cs` 是 `ypos × Config.FontSize / 100`（设备字号 32px）；
  本作标题 `ypos='-950'` 与 `CHARA_FACE4` 立绘 `ypos='-200'` 直接写字号百分比，被放大 20/17 倍。
- 修复：`Kotera render HtmlRunFlatten.kt` 百分比 ypos 统一按 `metrics.fontPixelSize` 折算，
  与 `DrawCmd`/`GraphicsSinkBridge` 口径一致；同步更新 `HtmlRunFlattenTest`、`ArtRowOverflowTest`
  （eraTW 语料自带「行数×行高/字号」换算，按字号折回仍精确落在整数行）。
- 复验（新包 `eraqueenaplus-1.0.8+9-51f325d-dirty-full-90480062.apk`，模拟器）：标题图完整、
  顶部留白 ~19px；优人物简介立绘 y=385..602，距「【优】」行顶 90px（PC 等比 88px）；主界面立绘正常。

## 1.0.9+10 重出（2026-12-18 22:17）

- 语料根新增 `emuera.config`（PC 端 Emuera 生成，UTC+8 22:04；3,126 B：字体 宋体 / 字号 17 / 行高 20 /
  窗口 900×700 / 深色底 13,24,38 等），本轮随包（上一版 1.0.8+9 包里 `entries-config 0`）。
  语料本体（525 ERB/ERH）零改动，`source_corpus_sha256` 仍为 `5d527326…`。
- staged `emuera.config` 走了安卓出厂校准：`ITEMS PER LINE FOR PRINTC=4 | MILLISECONDS FOR INFINITE LOOP
  WARNING=360000`（追加在文末两行，原日文键行原样保留），包内 `assets/emuera.config` 3,202 B，
  `entries-config 1 / bytes-config 3202`；vmdbg config 检查 72 键 / 0 告警 / 0 FFFD。
- 产物：`out/eraqueenaplus/eraqueenaplus-1.0.9+10-6ca5928-full-09cdb04e.apk`
  （46,284,280 B / sha256 `09cdb04ed1fb92e5b13f1c425364912ae0170b33a1dc94d50f441327273b7f32`）；
  Rust 腿 v24_1824，`program.erbc` sha 不变 `0e2b32ad…`；verify-smoke PASS（load/config/probe 全过）；
  `validate_port --port eraqueenaplus` 8/8 PASS；`manifest.py --check` 19 行通过。
- 模拟器冒烟（eratw_api34，smoke2.ps1 -Ids eraqueenaplus）：**pass=True** —— A 首屏（使用说明）→
  B「新的猎物 / START / EXTRA」（diff 82.5%，ink 0.59%）→ C 选 START → 提交主角设定；
  `red_word_hits=[]`、`fatal_app=0`、`fatal_foreign=0`，证据 `out/emulator-smoke2/eraqueenaplus.json`。

## CALLTRAIN 自动调教修复（2026-12-19 00:23）

- 症状（玩家截图）：调教中执行「实行调教菜单」报红字 ——
  `脚本错误中止本回合: CALLTRAIN 需要宿主提供训练流程能力（SystemOps）（COMSEQ_TRAIN 行232）`，
  版本 1.0.9 (build 10)。
- 复现（桌面 vmdbg，修前）：`call COMSEQ_TRAIN --addchara 0,1,2 --sets "FLAG[1550]=1;FLAG[1551]=0"`
  ⇒ `status=CODEEE`，location `COMSEQ_TRAIN:231`（`TRAIN/COM_REGISTER.ERB`），message 同上；
  触发点为 `USERCOM.ERB:212-213`（992 实行调教菜单）→ `COMSEQ_TRAIN:232` `CALLTRAIN FLAG:1550`。
- 根因：`CALLTRAIN` / `STOPCALLTRAIN` 是原版 `Process` 的**进程内**语句（`SetCommnds` /
  `ClearCommands`，`reference/emuera-cs/MinorShift.Emuera.GameProc/Process.cs:369-390`、
  `:1918-1930`），不是宿主能力。移植侧语句层只调 `SystemOps.callTrain/stopCallTrain`；
  `ExecContext` 默认实现直接抛 CodeEE，`ProcessRuntime` 只接入了 DOTRAIN 钩子，CALLTRAIN
  队列没有填充方、BeginFlow 的 CTrain 分支也停在未接 BLOCKED。
- PC 原版口径（`reference/Emuera1824+v24/src1824/Emuera/GameProc/Process.cs:217-239,278-285,
  376-430,495-512`）：`CALLTRAIN n` 拷贝 `SELECTCOM[1..n]` 进 `coms` 队列并置 `isCTrain`；
  `endCallEventTrain` 在 CTrain 时置 `skipPrint=true` 后 `SHOW_STATUS` → `SHOW_USERCOM` →
  `endCallShowUserCom` 清 `skipPrint`、从 `coms` 取 `systemResult` 并 `count++` →
  `trainWaitInput` 按 `comAble[i]==systemResult` 命中派 `EVENTCOM`、未命中打
  `コマンドを実行できませんでした` 并交 `USERCOM` → `endCallEventComEnd` 在
  `count==coms.Count` 时清队列/清 `skipPrint`/调 `CALLTRAINEND`/`needCheck=false`；
  各 `begin*` 入口与 `STOPCALLTRAIN` 的 `ClearCommands` 调 `CALLTRAINEND` 并按原版复位 `skipPrint`。
- 修复（全在 Kotera 引擎侧，语料/配置零改动）：
  - `core-vm/.../sem/ExecContext.kt`：新增 `callTrainHook` / `stopCallTrainHook`（进程内能力）；
  - `core-vm/.../sem/StatementExecutor.kt`：扁平/对象树两条分派优先走钩子，纯 sem 装置仍回落
    SystemOps 默认「未实现」口径；
  - `core-vm/.../proc/ProcessRuntime.kt`：接线钩子；按 SELECTCOM 数组实现 `SetCommnds`
    （长度校验文案取 zhs「CALLTRAIN命令的参数值超过SELECTCOM的元素数」）；队列存 `coms+count`；
    `commandsConsumed()` = `count>=coms.Count`；`STOPCALLTRAIN` 清队列并挂起 `CALLTRAINEND`，
    在下一系统步边界补调（VM 内不可重入；本语料零处 STOPCALLTRAIN）；
  - `core-vm/.../proc/BeginFlow.kt`：CTrain 全链落地（endCallEventTrain 置 skipPrint /
    endCallShowUserCom 清 skipPrint 并消费队列 / trainWaitInput comAble 反查与提示 /
    endCallEventComEnd 清 skipPrint / 各 begin 入口 `ClearCommands→CALLTRAINEND` 顺序与
    skipPrint 复位）；扩展 `BeginCallPort` 队列与 skipPrint 端口。
- 单测：新增 `CallTrainFlowTest`（8 例：队列消费、命中/未命中、耗尽 CALLTRAINEND、beginShop
  早退 cfg、skipPrint、ProcessRuntime 钩子拷贝/越界文案）+ `BeginFlowTest` 更新 2 例 +
  `StatementExecutorFlatTest` 钩子优先 2 例；相关定向套件全绿。
- 复验：修后 vmdbg 同命令 `status=PASS`（控制台正常输出「已登录指令 / 开始自动执行调教指令」）；
  `batch\gates.py` 三步全 PASS（manifest 19 行 / 对拍 7 行 / eraTW 红线三件
  `b4fc959b` / `37865257` / `10889c63` 逐字节相等）。
- 出包：`out/eraqueenaplus/eraqueenaplus-1.0.10+11-adafebe-dirty-full-ce1488b7.apk`
  （46,287,102 B / sha256 `ce1488b7d7be43e196b49d257585958c85534c97d491ae46228f953a47a329fe`）；
  v24_1824 Rust 腿（996 ms）；`program.erbc` 不变 `0e2b32ad…`；verify-smoke PASS（load/config/probe）；
  `validate_port --port eraqueenaplus` 8/8 PASS；`manifest.py --check` 19 行通过；版本账本已自动抬到
  1.0.11+12。
- 模拟器冒烟（eratw_api34，smoke2.ps1 -Ids eraqueenaplus）：**pass=True** —— A 首屏（使用说明）→
  B「新的猎物 / START / EXTRA」（diff 82.504%，ink 0.5858%）→ C 选 START 提交主角设定；
  `red_word_hits=[]`、`fatal_app=0`、`fatal_foreign=0`，证据 `out/emulator-smoke2/eraqueenaplus.json`。
- 备注：修前 `out/eraqueenaplus/` 旧包被改名为 `【安卓移植】eraQueenA+人外版.apk`，`manifest.py --check`
  曾报 build-result 指向旧 canonical 文件名缺失；已补回 canonical 副本后复跑 gates PASS，本轮出包已重产
  canonical 新包并清掉旧别名。
- 仓库状态（2026-12-19 00:26）：Kotera 远端 `main` 在本轮期间被并发推进到 `a31e8d8`
  （含 `0bd566b` 大同步；该树缺 `core-vm/src/commonMain|jvmMain`，`compileCorpus` 的
  compiler-digest 会直接报「源码树不存在」）；为不把未验证同步塞进本版且不破坏 APK 与
  gitlink 的一致性，本修复提交 `a790827` 已推到 Kotera 远端分支
  `fix/eraqueenaplus-calltrain`，父仓 gitlink 指向 `a790827`；未强推 `main`，
  待那边补齐 KMP 目录后可 fast-forward/merge 到 main。

## 桌面批量探针落地 + UPCHECK/CUPCHECK 修复（2026-12-19 01:10）

- 需求：手机端「点一个游戏选项」触发脚本红字，桌面需要能**批量调用函数/方法**提前扫出
  这类只在特定选项路径才走到的引擎缺口。
- 方案落地（Kotera `tools/vmdbg` 新增 `probe` 子命令）：
  - 先装配会话（可 `--seed-snap <快照>`，可取 explore 的 `seed.dbg`；再统一应用
    `--pre` / `--addchara` / `--sets` / `--inputs` 作为公共基线）；
  - 每次函数调用前：`SnapShots.restore` 还原变量面+RNG → `ProbeMemorySnapshot` 补还
    **存档格式不覆盖的非 SAVEDATA 全局用户变量/系统全局数组**（eraQueenA DIM.ERH 有 90 个
    非 SAVEDATA `#DIM`）→ `ProcessRuntime.resetTransientForProbe` 复位 CALLTRAIN 队列、
    skipPrint/mesSkip/saveSkip、quitRequested、BEGIN 状态机锚点与瞬态标志；
  - 以形参个数的 0/空串调用 `callFunction`，单函数 `--wall-ms` 墙钟预算 + 异常全捕获；
    输出 `probe.jsonl`（字段同 sweep.jsonl）+ `summary.md`，把 message 命中
    「需要宿主提供 / 尚未实现 / 未接线 / 未实现 / NotImpl」的失败列为**宿主能力缺口（高信号）**
    置顶，其余失败按指纹聚簇。
  - 典型用法（真语料，修后）：
    `java -cp tools/vmdbg/build/install/vmdbg/lib/* com.eratw.port.vmdbg.MainKt --erbc <erbc.v1> --game "C:/game/eraQueenA+人外扩展版" --work <work> --no-digest-check --steps 300000 probe --out <out> --seed-snap out/eraqueenaplus/vmdbg-explore-human/out3/seed.dbg --sets "TARGET=0;PLAYER=0;ASSI=-1;MASTER=0" --wall-ms 1000`
    （窗口化选项路径可加 `--sets "RESULT=992" --only "^USERCOM$"` 等收窄）。
  - 实跑读数：2606 个非事件/非合成函数；带训练基线 `TARGET=0;PLAYER=0;ASSI=-1;MASTER=0`
    时 **PASS 2251 / 失败 355（CODEEE 260、WALL_LIMIT 95）/ 高信号 0**；无训练基线时
    TARGET=-1 导致大量 `角色数组变量...第1个变量(-1)` 前置噪声（891 PASS / 1715 失败），
    说明探针需要对目标玩法注入合理前置状态（seed 快照或 `--sets`）。
  - probe 单测 `ProbeTest`（隔离：`MINI_MUTATE` 改 `GLOBAL_TOTAL=123` 后 `MINI_EXPECT_BASE`
    仍 PASS；事件/方法跳过、高信号判定）；`MiniCorpus` 增 `MINI_MUTATE`/`MINI_EXPECT_BASE`，
    `SweepTest` 分片清单同步补 2 键。
- probe 扫出且已修的第二类引擎缺口：**UPCHECK / CUPCHECK** 也是进程内参数结算语句
  （`Process.ScriptProc.cs:246-254` → `VariableEvaluator.cs:1528-1625`），不是 SystemOps 宿主能力。
  `ERB/TRAIN/SOURCE.ERB:2303` 在每条调教指令的 `SOURCE_CHECK` 末尾调用 `UPCHECK`（1 处）；
  修前 `SystemOps.upcheck` 默认抛「UPCHECK 需要宿主提供参数结算能力（SystemOps）」，
  即 CALLTRAIN 修好后真正执行调教指令仍会在这里撞红。
  - 修复：`core-vm/.../sem/StatementExecutor.kt` 两条路径（对象树/扁平）直接实现
    `execUpCheck` / `execCupCheck`（不再经 SystemOps）：取 `TARGET`，按
    `min(PALAM, UP, DOWN)`（CUPCHECK 用角色 `CUP/CDOWN`）逐项 `PALAM += up - down`，
    `up<=0&&down<=0` 跳过，`!skipPrint` 打印 `名 旧值+增量=新值`（负向用 `-`），循环后清
    对应 `UP/DOWN`（CUPCHECK 只清该角色 `CUP/CDOWN`）；UPCHECK 的 `TARGET` 越界仍清全局两表，
    CUPCHECK 越界直接 no-op；整数更新按 JVM 64 位自然回绕（对齐原版 `unchecked`）。
  - 单测：新增 `core-vm/.../sem/UpCheckTest.kt`（5 例：结算/打印/清表、skipPrint、越界清表、
    CUPCHECK 指定角色与只清该角色、CUPCHECK 越界 no-op，含树/扁平双路一致）；从
    `StatementExecutorFlatTest` 的 SystemOps 调用面移出 UPCHECK/CUPCHECK，并从
    `DualPathCorpusMain` 的宿主能力跳过表移除（两路现均直接执行）。
  - 复验：针对 `SOURCE_CHECK` 单独 probe（seed + `--sets "TARGET=0;PLAYER=0"`）`PASS`（3098 步）；
    全量 probe 高信号 0。
- 探针其余失败归类：CODEEE 260 条基本为伪造空实参/前置状态导致
  `角色数组变量...超出角色登记编号最大范围`（真实对话不会出现）、`#FUNCTION(S)` 被 CALL
  的语料既有噪声（`BIND_CHECK_A`/`GET_TALENTNAME`/`DATE_PLACES` 等）；唯一非噪声 CODEEE
  `SET_AFTERWARDS:63 → 没有找到指定的函数"@SET_SLAVE_AFTERWARDS"` 是语料自身死代码
  （`AFTERWARDS.ERB:60` 定义的函数没有任何有效调用，唯一调用点在 `WORK.ERB:1674` 被注释；
  `EVENT_K.ERB:725` 同名函数也被注释；PC 原版同样会报），按 strict 口径不改语料。
  WALL_LIMIT 95 条为带 `INPUT` 菜单循环的函数（ImmediateInputSink 恒回默认值，无有效选项时
  一直重问直至墙钟），非引擎错误。
- 出包：`out/eraqueenaplus/eraqueenaplus-1.0.11+12-a044e61-dirty-full-ecb6950a.apk`
  （46,289,168 B / sha256 `ecb6950af12d0168d782d369ed1801c3019f4757aa3f550d0cb90884f68ae77d`）；
  v24_1824 Rust 腿（763 ms）；`program.erbc` 不变 `0e2b32ad…`；verify-smoke PASS（load/config/probe）；
  `validate_port --port eraqueenaplus` 8/8 PASS；`manifest.py --check` 19 行通过；
  `batch\gates.py` 3 步 PASS（红线三件逐字节相等）；版本账本自动抬到 1.0.12+13。
- 模拟器冒烟（eratw_api34，smoke2.ps1 -Ids eraqueenaplus）：**pass=True** —— A 首屏（使用说明）→
  B「新的猎物 / START / EXTRA」（diff 82.504%，ink 0.5858%）→ C 选 START 提交主角设定；
  `red_word_hits=[]`、`fatal_app=0`、`fatal_foreign=0`，证据 `out/emulator-smoke2/eraqueenaplus.json`。
- 定向单测：`UpCheckTest`、`CallTrainFlowTest`、`BeginFlowTest`、`AutoSaveChainTest`、
  `ComEndInvalidValueTest`、`StatementExecutorFlatTest`、`ProbeTest`、`SweepTest` 全绿。
