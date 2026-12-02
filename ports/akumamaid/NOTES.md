# akumamaid（eraAkumaMaid）移植备注

状态：**完成**（A2 纯 ERB 补层 + 11 条调试切片的 degraded allowlist）：
编译面解析失败 191 → 11 → **0**（兼容档下 11 条全部在册、降级成入口 THROW 桩）。

## 0. 玩家感知（一句话）

只有「隐藏调试入口 `@DEBUG_FLAG`」不可用（商店画面输入 88224646 进入；调用时按原版语义抛
「函数装载出错」错误屏，可被 TRYC 捕获，不静默返回默认值）。正常玩法、存档、`TR_NAME`
显示层均不受影响；原版 Emuera/Anchor 对同一段语料同样判「该函数不可用」（§5 有锚）。

## 1. 结论

- 失败分类：**A2 原生扩展（不是 A1 语料缺 ERB 层）**。
- 缺的符号只有一个：`TR_NAME`。它是游戏随包引擎 **`Emuera-Anchor.exe`** 在
  Emuera1824+v24 之上扩展的**原生表达式函数**，本仓引擎（Kotera）没有注册它。
- 语料侧用量（只读扫描，`C:\game\eraAkumaMaid\ERB`）：
  138 处调用 / 55 个文件；族分布 `ABL` 87、`PALAM` 27、`ITEM` 14、`MARK` 4、
  `EXP` 4、字符串 `"EX"` 2。三档引擎同型（`out/akumamaid/build.log` 历史记录 191 条失败切片）。
- 补法：`ports/akumamaid/compat/erb/COMPAT_TR.ERB` 纯 ERB 复刻，构建期按
  `ports/akumamaid/compat.yaml` 的 `compat.erb` 声明合入语料副本（`batch/build_all.py`），
  **原语料一字节不动**。

## 2. 语义证据（反编译锚）

`Emuera-Anchor.exe`（本语料随包的引擎）反编译得到（ilspycmd，本机实测）：

- `MinorShift.Emuera.GameData.Function.FunctionMethodCreator.TRNameMethod`
  - `CheckArgumentType`：`TR_NAME(族, 键)` 恰好 2 参；族必须是**字符串**或 **VariableTerm**
    （裸变量 token）；键必须是**字符串**或**整数**。
  - `GetStrValue`：族 → 类别名（`ABL→"Abl"`、`MARK→"Mark"`、`EXP→"Exp"`、`ITEM→"Item"`、
    `PALAM→"Palam"`（`Param`）、`EX→"Ex"`、`TALENT/TRAIN/BASE/…` 同理，共 27 族）；
    键是字符串 → 必须在该族 CSV 名字表里 `isDefined`，否则运行期 `CodeEE`；
    键是整数 → 在该族关键字表反查名字。
    两条路最后都走 `Translation.translate(名字, 类别)`。
- `MinorShift.Emuera.GameData.Variable.Translation`
  - `loadTranslationData`：逐族读 `CSV/<族>_TR.csv`（27 张），不存在就跳过；
  - `translate`：字典命中返回译文，**未命中原样返回**。
- 语料里真实存在的翻译表：`CSV/{ABL,Ex,EXP,ITEM,MARK,PALAM,TALENT}_TR.csv` 七张；
  ERB 侧另有同源表 `ERB/TRANSLATION/ABL_TR.ERB`、`EXP_TR.ERB`、`ITEM_TR.ERB`、
  `STRINGS_TR.ERB`（`@MARK_TR` :706、`@PALAM_TR_FULL` :1456、`@BASE_TR` :1044 等）。

## 3. 本层实现（`compat/erb/COMPAT_TR.ERB`，由 `compat.yaml` 的 `compat.erb` 引入）

入口 `@TR_NAME(ARGS, ARGS:1)`：

1. `ARGS:0` 是**非数值字符串** ⇒ Anchor 的「族名字符串」形态，按族分派（语料只有 `"EX"`）；
2. `ARGS:1` 是**非数值字符串** ⇒ 名字键：在 `ABL_TR / MARK_TR / PALAM_TR_FULL / EXP_TR /
   ITEM_TR` 上逐族探测，命中即返回，全不命中**原样返回**（= Anchor 的「CSV 无此键原样返回」）；
3. 其余 ⇒ 下标键且族名已丢（语料仅 `TR_NAME(PALAM, LCOUNT)` 两处）⇒ 按 PALAM：
   `PALAM_TR_FULL(PALAMNAME:下标)`。

下标键 + 字符串族（`TR_NAME("EX", LCOUNT)`，唯一一处 `TRAIN/SOURCE.ERB:1143`）：
`Ex_TR.csv` 只有 CSV 没有 ERB 表，故内联该 CSV 前 6 条（该处 `FOR LCOUNT, 0, 6`）：

| 下标 | 名字 | 译文（`CSV/Ex_TR.csv`） |
|---|---|---|
| 0 | Ｃ絶頂 | Ｃ Orgasm |
| 1 | Ｖ絶頂 | Ｖ Orgasm |
| 2 | Ａ絶頂 | Ａ Orgasm |
| 3 | Ｂ絶頂 | Ｂ Orgasm |
| 4 | Ｍ絶頂 | Ｍ Orgasm |
| 5 | 尿道絶頂 | Ｕ Orgasm |

该处源码 `SUBSTRING(TR_NAME("EX", LCOUNT), 0, STRLENS(...) - 7) + " Orgasm"` 依赖译文
恰好是「首字母 + \" Orgasm\"（7 字符）」，上面的映射满足这一形状。

## 4. 已知降级（逐条）

1. **族名丢失**：裸变量 token 在纯 ERB 形参里被求值成整数（`ABL` → `ABL:0`），用户函数拿不到
   「是哪个族」。故名字键改为五张表探测。若某键在两张表里都有（实测只有 `欲望`：ABL 与
   PALAM_TR_FULL，两处译文都是 `Desire`，无差异），先命中的 ABL 胜出。
2. **键名未在族表定义**：Anchor 抛运行期 `CodeEE`（中止），本层原样返回 → 从「报错」降级为
   「显示原名」。纯 ERB 读不到 CSV 定义面，这一条无法等价复刻；语料实际用键都在表内。
3. **CSV 与 ERB 表个别措辞不同**：例如 PALAM `快Ｃ` 在 `CSV/PALAM_TR.csv` 是 `C Pls.`、
   在 `ERB/TRANSLATION/STRINGS_TR.ERB:1476` 是 `C Pleasure`。本层取 ERB 表（与语料其余显示一致）。
   影响仅显示宽度：`TRAIN/UPCHECK.ERB:56` 用 `TEXT_LJ(..., 8)` 对齐，更长的英文名可能略歪，无功能影响。
4. **其它族**（TALENT/TRAIN/BASE/…）未映射：语料对 `TR_NAME` 只用上述 6 族，其余原样返回。
5. **`TR_NAME("EX", 下标)` 下标超出 0..5**：回 `TOSTR(下标)`（语料不会发生）。
6. **（P0 回炉 2026-12-01）字符串赋值的右值是「格式化字符串」，不是表达式** —— 初版
   `COMPAT_TR_BY_KEY` 写成 `LOCALS = ABL_TR(ARGS)`（裸调用、无 `%…%`），编译后该语句被
   **折成常量字面量** `ABL_TR(ARGS)`（erbc 里首指令 `SET 0,0,-1`，无函数调用），
   运行期把源码文本当译文返回 ⇒ 影响 136/138 处 `TR_NAME`（只走家族字符串键的那 2 处不受影响）。
   **根因是 shim 写法，不是 Kotera 编译相位缺陷**：
   - 原版语义锚：`reference/emuera-cs/…/GameProc.Function/ArgumentParser.cs:1024-1040`
     （`SP_SET_ArgumentBuilder`，字符串左值 + `=`）——
     `ExpressionParser.ToStrFormTerm(LexicalAnalyzer.AnalyseFormattedString(charStream, EoL, trim:true))`：
     右值按**格式化字符串**解析，`%…%` 才是表达式洞，裸文本是字面量；
   - Kotera 同口径复刻（**不是缺陷**）：`core-vm/…/stmt/ArgBuilders.kt:1909-1929`
     （`analyseFormToEol` + `FormStringTerm.fromLexerStrForm`，注释已标 spec: ArgumentParser.cs:1025-1029）；
   - 最小复现（vmdbg + 最小语料）：`LOCALS = ABL_TR(ARGS)` → 屏上 `[ABL_TR(ARGS)]`（错）；
     `LOCALS = %ABL_TR(ARGS)%` → `[Servitude]`（对）；同函数里 `RETURNF ABL_TR(ARGS)`
     一直是对的（RETURNF 取表达式，不走 form 串）；
   - 修法：5 处改成 `LOCALS = %<表>(ARGS)%`（`COMPAT_TR.ERB:75/78/81/84/87`）；
   - 数据级前后证明（同一段 erbc 的原始字节）：修复前另有**独立常量池条目**
     `ABL_TR(ARGS)`/`MARK_TR(ARGS)`/`PALAM_TR_FULL(ARGS)`/`EXP_TR(ARGS)`/`ITEM_TR(ARGS)`
     （各 1 条，与语句原文并排：`LOCALS = ABL_TR(ARGS)SETLOCALSASSIGNMENTABL_TR(ARGS)`）；
     修复后同一位置变成 `LOCALS = %ABL_TR(ARGS)%SETLOCALSASSIGNMENT#EXPR_RETS#1` ——
     **常量池条目 0 处**（剩下的 1 处是语句原文的诊断留痕，不是常量），
     program.erbc 91,143,169 B → 91,143,345 B。

## 5. 依赖与未落地

- **依赖** `emuera.config` 的「ユーザー関数の引数に自動的にTOSTRを補完する:YES`
  （`CompatiFuncArgAutoConvert`，本语料 `emuera.config` 已置 YES，实测 cp932 解码）：
  纯 ERB 函数只能用 `ARGS`（字符串通道）承接 `TR_NAME(ABL, ...)` / `TR_NAME(PALAM, LCOUNT)`
  这种混合型实参，int 实参需要该开关转字符串。关掉它会在调用点报「从整转换为字符串型」。
  Anchor 原生函数有逐参类型特判，用户函数没有 —— 这是纯 ERB 化的硬边界。
- **11 条调试切片的降级处置（已落地，组长裁决走 degraded allowlist）**：
  编译面剩的 11 条解析失败切片全在 `ERB/SYSTEM/SYSTEM_DEBUG.ERB`（`@DEBUG_FLAG`，源文件
  1 基行 561–764）：`#DIMS VARS` 与 Emuera 的调试命令 `VARS` 同名，`VARS = CFLAG` 等 10 行
  被按命令解析成「变量名不能为空」。三条约束共同决定处置：
  ① 不是 TR_* 问题、补层修不了（缺陷在别的文件的声明里，本文件不含 `TR_NAME`）；
  ② **原版同拒**：`GameData/IdentifierDictionary.cs:389-394`（`CheckUserPrivateVarName`
     对 `SystemInstrument/SystemMethod` 冲突给 warnLevel 2 = 错误行）⇒ 原版里
     `@DEBUG_FLAG` 本来就是「函数不可用」，不是移植回归；
  ③ 语料不许改源。
  ⇒ 按 `--allow-parse-failures` + `-PcompileMode=compat` 既有机制登记：
  - 清单：`ports/akumamaid/parse-allowlist.tsv` —— 11 条 `文件:行号`（行号口径 = erbcc 失败
    清单原文的 `文件:行号`，即 **0 基行索引 = 1 基行号 − 1**；清单须与当次失败集合逐条相等）；
  - 编译：`batch/build_all.py` 见该清单即追加 `-PcompileMode=compat
    -PallowParseFailures=<清单绝对路径>`，清单内切片编成入口 THROW 桩（调用时立刻抛原版
    `CalledFailedFunc` 文案，不静默返回默认值）；
  - 出包：`pack_release.py` 追加 `--allow-degraded-corpus`（否则
    `report_degraded_corpus` 会因随包 manifest 的 `degraded-slices` 段拒出包）；
  - 留痕：随包 `assets/erbc.v1/manifest.txt` 写 `degraded-slices 11` + 11 条
    `degraded 文件:行 文案`；构建侧投影写 `out/<id>/compat.txt`（compat 文件 +
    degraded 条数/条目）。`package.report` 由 app/buildSrc 生成，本 lane 不动它；
    降级条数的随包真源就是 manifest 的 `degraded-slices` 段。

## 6. 构建接线（`batch/build_all.py`）

- `ports/<id>/compat.yaml` 的 `compat.erb` 非空时：把游戏根镜像到 `build/compat-staging/<id>/`
  （目录 junction / 文件硬链接，失败退化复制），把 `compat/erb/*.ERB` 合进镜像的 `ERB/`，
  再把 `ERATW_CORPUS` / `ERATW_GAMEDIR` / `pack_release --game-root` 全指镜像；
  清单写 `out/<id>/compat.txt`（文件、来源、字节、sha256 前 12）。
- `ports/<id>/compat.yaml` 的 `allowlist.file` 在册时（本款 `parse-allowlist.tsv`，11 条）：该款编译走兼容档
  （`-PcompileMode=compat -PallowParseFailures=<清单>`），出包命令追加
  `--allow-degraded-corpus`；见 §5。
- 既无 `compat.erb`/`compat.patches` 也无 `allowlist.file` 的 port（本款外其余 9 个 PASS port
  的 `compat.yaml` 就是空声明）：编译/出包命令与路径**逐字不变**
  （2026-12-01 用 `--dry-run --only erafgok,eraav,rorona,eraqueenaplus` 与改动前输出做过
  byte-for-byte 对拍；迁移到 `compat.yaml` 后由 lane-21 的新流水线按空列表走原路径）。
- `C:\game` 只读、原语料未改：镜像只用 junction/硬链接 + 复制补层文件。

## 7. 验收（本 lane 已跑）

全部读数均**不走 gradle**：用 Kotera 的 erbcc 直跑（`build/install/erbcc/lib` 的 jar 快照 +
`--engine-profile v24_1824 --foreign-corpus --require-fold`，cwd=Kotera），与 `:tools:erbcc:compileCorpus`
同参数同口径；因此不占 build slot。

- `python -m py_compile batch/build_all.py` → exit 0；`--dry-run --only akumamaid` → exit 0，
  打印补层清单、镜像路径、`-PcompileMode=compat -PallowParseFailures=…` 与
  出包 `--allow-degraded-corpus`。
- 无 compat/allowlist 的 port 零变化：`--dry-run --only erafgok,eraav,rorona,eraqueenaplus`
  改动前后输出 **byte-for-byte 相同**（`Compare-Object` 空集）。
- **严格档**（补层生效、不挂清单）：869 文件 / 5275 切片 → `TR_NAME` 未定义 0 条，
  解析失败切片 **191 → 11**（余 11 = §5 的 `VARS`），exit 1。
- **兼容档**（补层 + 11 条清单，2026-12-01T16:53:55+08:00 起跑，**90 s**，exit **0**）：
  869 文件 / 5275 切片；**清单外失败 0 条**；11 条在册切片降级成 THROW 桩
  （stderr 原文：`兼容档：11 条预期内失败，切片降级为入口 THROW 桩随包`）；
  `manifest.txt` 写 `degraded-slices 11` + 11 条 `degraded SYSTEM/SYSTEM_DEBUG.ERB:行号 …`
  （下发：`program.erbc` 91,143,169 B / sha256 `221c4b21…`，`program.meta` 1,795,829 B /
  sha256 `9f5f4279…`，源文件 869 条）。
- 未跑：整包出包（会拉 gradle，属 lane-11b 收口面）；真机显示面未验证。

### P0 回炉验证（2026-12-01，`COMPAT_TR.ERB` form-string 修复）

- **最小语料控制实验**（vmdbg 直跑，无字符需求）：`@T_BARE` = `LOCALS = ABL_TR(ARGS)` →
  屏上 `[ABL_TR(ARGS)]`（复现）；`@T_PCT` = `LOCALS = %ABL_TR(ARGS)%` → `[Servitude]`（修复形态）；
  同函数 `RETURNF ABL_TR(ARGS)` → `[Servitude]`（一直正常）。
- **真实 shim 端到端**（`COMPAT_TR.ERB` + 最小桩表语料，vmdbg）：家族丢失路径
  `TR_NAME(0, …)`：奉仕精神→[Servitude]、屈服刻印→[Submission Mark]、快Ｃ→[C Pleasure]、
  Ｖ経験→[V Exp]、媚薬→[Aphrodisiac]；下标路径 `TR_NAME(0, 0/10)`→[Loyalty]/[C Pleasure]；
  家族字符串 `TR_NAME("ABL", …)`→[Servitude]；`TR_NAME("EX", 0/5)`→[Ｃ Orgasm]/[Ｕ Orgasm]；
  未知键→原样 `[zzz]`。
- **真实 akumamaid 语料探针**（staged 语料临时加 `ZZ_PROBE_TR.ERB`，编译后 vmdbg 直调，
  探针函数内 `ADDCHARA 1` 现场造角色以走裸 token 形态）：
  `TR_NAME(MARK, "屈服刻印")` → **[Submission Mark]**；
  `TR_NAME(ABL, "奉仕精神")` → **[Servitude]**；
  `TR_NAME(PALAM, 10)` → **[C Pleasure]**。
- **编译面**（修复后重编）：严格档 869 文件 / 5275 切片 / `TR_NAME` 未定义 0 / 解析失败 11
  （= allowlist 在册 11，exit 1）；兼容档（含 11 条 allowlist）**exit 0**、
  开始 2026-12-01T17:56:35+08:00 / 54 s、清单外失败 0、`degraded-slices 11`，
  `program.erbc` 91,143,345 B / sha256 `5f3ba222…`。
- 工具限制：共享根的 `tools/vmdbg/build/install` 是 2026-11-14/15 旧档，`--addchara` 不生效
  ⇒ 通用探针改用「同路径数值形态」（`TR_NAME(0, …)` 与裸 token 只差 arg0 取值来源）；
  裸 token 真形态改用「语料内 `ADDCHARA` 探针函数」验证（同上第三条）。重建 vmdbg 需 gradle
  且会写共享根 `eratw-安卓移植计划`（PLAN §2.7 禁改），本 lane 未做。


## 8. TODO(verify) / 维护

- 运行期未验证：`TR_NAME` 返回值只过了编译面；`@TR_NAME` 的 `ARGS` 绑定依赖 §5 的开关，
  建议 lane-11b 出包后在桌面 VM 抽一处（`ABLUP/ABLUP.ERB:132` `%TR_NAME(MARK,"屈服刻印")%`
  应显示 `Submission Mark`）看显示是否正常。
- **allowlist 维护**：清单必须与当次编译的失败集合**逐条相等**（多一条未命中、少一条未登记
  都会让 erbcc 退 1）。语料升级或 `SYSTEM_DEBUG.ERB` 行号漂移时，重跑兼容档按 stderr 的
  「容错清单已过期 / 清单外的失败」两桶提示更新；两个提示的修法相反（行号漂移 vs 新增失败）。
- Anchor 的 `Translation.translateALL` / `TRCHARA*.CSV` 通道语料未用，未复刻。
