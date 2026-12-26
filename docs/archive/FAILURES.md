# EraPorter 批量出包 FAIL 证据（2026-12-01；2026-12-09 引擎同步复测；2026-12-09 eratohoymaem 转 PASS）

> **历史归档说明（2026-12-26）**：原根目录 `FAILURES.md` 的历史出包排障记录（覆盖 2026-12-01～12-10 期间 15 款候选的复测过程，当时「只剩 1 款未成」的阶段结论在后续换档与补丁后已被解决），于 2026-12-26 归档。**当前 19 个在册端口均为 PASS，最新矩阵见 [compatibility.md](../compatibility.md)。**

> **2026-12-09 二次复测记录（14/15）**：引擎 pin 从 `6be2a60f3` 升到 `e290b3835`（12-08 上游同步；此后又经 `b2d7d79` → `6fffe0e`，2026-12-10 起再叠 Rust 腿同步 `7d2a3b6`）后，
> 13 款 PASS 全部在同一 pin 上重出；**eratohoymaem 本轮转 PASS**（strict 编译 0 失败、degraded = 0）：
> 旧记录里的「TR_* 缺层」是误判（全语料 `TR_*` 标识符 0 个），真实失败面是「v24 命令面缺
> `TRYCALLFORMF`/`UPDATECHECK`」+「2 处语料笔误」+「21 条局部变量撞 Emuera 系统变量名」，
> 用换档（em_ee_1824_v22）+ 8 份声明式补丁全部清零，详见 `ports/eratohoymaem/NOTES.md`。
> 本文件现在只剩 **1 款**未成：eramegaten（`ArgSubscriptOnlyConst`，原版四树同拒）——
> 用新引擎按 v24_1824 档复测仍失败、报错签名不变；结论：不是引擎或流水线问题，属
> 语料侧缺陷 / unknown-fork。下方「eratohoymaem」一节保留为历史证据，末段附本轮纠正。


- **归因口径（收口复判）**：A1 = 语料缺 ERB 层（可补层）；A2 = 原生扩展（目标自定义引擎的 exe 原生符号，compat 补层可解）；A3 = 档位能力（命令 / 保留名 / 内建名，需 Engine Profile 按档收窄）；A4 = 未知 fork 不兼容（无锚 / 原版同拒，净不可修）；C = erbcc 编码器缺陷。
- **分流结论**：15 款 -> **PASS 14**（既有 8 包 + akumamaid 1.0.2+3 + Wave2 的 eraAWT/eraMaouEx strict + Wave3 rorona 声明式补丁 + Wave4 erafgok 原生层补 ERH/erasqc VARS 调试面 allowlist + Wave5 eratohoymaem 换 em_ee 档 + 8 份声明式补丁）/ **未成 1**（eramegaten：`ArgSubscriptOnlyConst` 四树同拒 + 全量符号表差异）。
- **归因依据**：C:/DSH/compat-series/verify/a-preflight-summary.md（19 个语料根 / 44,424 文件 / 459,799 符号的定义索引 + exe 原生符号探针）、C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md（Eremuera / IM / 0.22 三处旧归因作废）、C:/DSH/compat-series/out/A-VERIFY.md（akumamaid 重出包 + 复验）、C:/DSH/compat-series/out/WAVE2-PACKS.md（Wave2 eraAWT / eraMaouEx 重出读数与 APK 校验）。
- 环境：Windows / JDK 17 / Android SDK / Kotera 子模块（本批出包时 pin 见 MANIFEST 与 `git submodule status`；2026-12-09 出包档为 `e290b3835`，现行 pin 已前移）/ Python 3.14 + PyYAML；
  出包参数固定 --foreign-corpus --offline --no-update --allow-debug-sign --no-seed-qol-db --no-require-seed-qol-db。
  引擎档按 v24_1824 -> em_ee_1824_v22 -> snake_4981 自动回退；完整证据见 out/<id>/build.log。

## A2 原生扩展（已解决 -> PASS）：akumamaid（eraAkumaMaid）

- **缺陷面**：TR_NAME 是目标自定义引擎（Emuera-Anchor.exe）的原生函数，语料 0 定义（exe 探针 utf-16-le@668702；使用点 ERB/TRAIN/COUNTER_SYSTEM.ERB:828），三档引擎均报「未定义的标识符 TR_NAME」。
- **处置**：ports/akumamaid/compat/COMPAT_TR.ERB（6,485 B）按原版语义补 TR_NAME（族名 / 下标 / 键三条路径）；11 条在册降级（SYSTEM/SYSTEM_DEBUG.ERB 的 @DEBUG_FLAG 调试面：1 切片 + 函数体内 10 行；原版 Emuera IdentifierDictionary.cs:389-394 同拒），走 v24_1824 compat 档（-PcompileMode=compat -PallowParseFailures=ports/akumamaid/parse-allowlist.tsv）。
- **读数**：编译 869 文件 / 5,275 切片 / **清单外失败 0** / exit 0 / degraded-slices 11；program.erbc 91,143,345 B sha256 5f3ba222…；APK 内 emuera.config 3,735 B sha256 5ac3cb9a…（严格 UTF-8，0 个 U+FFFD）；APK 1.0.2+3 / 112,254,252 B / sha256 3158f4cb…（aapt2 versionCode=3 versionName=1.0.2；zip 1848 条目；引擎印章 v24_1824）。
- **运行期**：桌面 VM 用 APK 内 config 复验 7 项 TR_NAME 抽样全绿（Servitude / Submission Mark / C Pleasure / V Sense / Ｃ Orgasm / Desire / COMPAT_TR_BY_KEY），无 CodeEE。
- **遗留**：真机抽样未做（无 adb，命令见 A-VERIFY §7.4）。

## A3 档位能力（保留名冲突）：erasqc（eraSQC）

复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraSQC/ERB" "-Pout=../out/erbc/erasqc" "-PeratwEngineProfile=em_ee_1824_v22" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    SYSTEM_DEBUG.ERB:282 语句解析错误(行:283,列:0): 变量名"VARS"为Emuera所使用的变量或者命令名 | #DIMS VARS
    SYSTEM_DEBUG.ERB:295 语句解析错误(行:296,列:0)VARS: 变量名不能为空 | VARS = CFLAG
    SYSTEM_DEBUG.ERB:298 语句解析错误(行:299,列:0)VARS: 变量名不能为空 | VARS = ABL
汇总：本款共 11 条解析失败切片（reserved_name×1 + reserved_name_empty×9），三档引擎均同型。
归因（a-preflight）：**保留名冲突** —— VARS 是 Emuera 内建变量名（参考锚：cs Lang.cs:3682 / v24 IdentifierDictionary.cs:288-310 同样把内建变量/命令名判为用户变量非法）；#DIMS VARS 被拒后，VARS = CFLAG 等 9 行被判「变量名不能为空」。#DIMS 语法本身四棵参考树皆支持，**不是语法缺层**。
下一步：Engine Profile 按档收窄内建变量/保留名集合（lane-05/06），或由 lead 立项裁决档位语义；不建议改原语料。

## A4 未知 fork 不兼容（无锚 / 原版同拒）：4 款 + eraMaouEx 原 A4 已 strict 重出 PASS

> A4 判定依据 = **无锚 / 原版同拒**，与版本串无关（0.22.27201 是 .NET bundle assembly fileVersion，不是引擎版本；PE FileVersion：Rorona 1.824.0.0、eraMegaten 0.2.6.0）。这 4 款**不再归「Eremuera 专有语法」**。

### erafgok（eraFGOK）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraFGOK/ERB" "-Pout=../out/erbc/erafgok" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    DEBUG.ERB:239 语句解析错误(行:240,列:-1)PRINTFORMLC: 解析错误(行:240,列:0): { } 内的表达式不是数值型 | PRINTFORMLC [{LOCAL,4,RIGHT}] %CSTRNAME:LOCAL%：{CSTR:ARG:LOCAL}
    DEBUG.ERB:263 语句解析错误(行:264,列:-1)PRINTFORML: 解析错误(行:264,列:0): { } 内的表达式不是数值型 | PRINTFORML %CSTRNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
    DEBUG.ERB:267 语句解析错误(行:268,列:-1)PRINTFORMW: 解析错误(行:268,列:0): { } 内的表达式不是数值型 | PRINTFORMW 修改完毕，%EXNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
归因：A4「{ } 内表达式不是数值型」×3（参考四树同拒：cs Lang.cs:1162 / v24 ExpressionParser.cs:157），净不可修；另 A1 缺 ERB 层 デイリー_ジャンル_その他（undefined_identifier×1，可补层）。
下一步：A4 项登记 unknown-fork / 原版同拒；A1 项并入 ports/erafgok/compat 补层（另立项）。

### eramegaten（eraMegaten）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraMegaten/data/ERB" "-Pout=../out/erbc/eramegaten" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:552 语句解析错误(行:553,列:0)CS_DICEROLL_S_STATE: 函数"@CS_DICEROLL_S_STATE"的参数错误:函数定义的参数下标必须指定为一个常量（ArgSubscriptOnlyConst）：'STATE_DATA_V:CSS3_STATE' | @CS_DICEROLL_S_STATE, ARG, ARG:1 = -1, ARG:2, STATE_DATA_V:CSS3_STATE, STATE_DATA_V:CSS3_TURN, STATE_DATA_V:CSS3_SUB1 =
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:572 语句解析错误(行:573,列:0)CS_DICEROLL_STATE: 函数"@CS_DICEROLL_STATE"的参数错误:函数定义的参数下标必须指定为一个常量（ArgSubscriptOnlyConst）：'STATE_DATA_V:CBV_STATE' | @CS_DICEROLL_STATE, ARG, ARG:1 = -1, ARG:2, STATE_DATA_V:CBV_STATE, STATE_DATA_V:CBV_TURN = 1, STATE_DATA_V:CBV_TIMING =
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:526 @CS_DEMON_SUMMON_FIELD 切片含解析失败行（函数不可用）
归因：A4 ArgSubscriptOnlyConst ×4（**参考四树同拒**：cs ErbLoader.cs:775 / em:617 / skia:690；v24 ErbLoader.cs:554-559 内联同义日文）+ A4「@函数名(形参) 原型写法」1 处（画像合成.ERB:43 グラフィックID，无锚）；另 A3 RESULTF 保留名、A1 缺 ERB 层 グラフィックID。
下一步：A4 登记 unknown-fork / 原版同拒；A3 归 Engine Profile 档位能力；A1 另立项补层。

### eratohoymaem（eratohoYMAEM）——**已解决，转 PASS（2026-12-09）**

> 本节保留为历史证据；纠正见「下一波」后的《eratohoymaem 复判》与 `ports/eratohoymaem/NOTES.md`。
> 一句话：旧归因的「TR_* 缺层」是误判（`TR_*` 标识符 0 个），真实失败面 = 换档（v24 缺
> `TRYCALLFORMF`/`UPDATECHECK`）+ 2 处语料笔误 + 21 条保留名冲突；换 em_ee 档 + 8 份声明式补丁后
> strict 0 失败、degraded 0，APK 75 MB 冒烟全绿。

复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eratohoYMAEM/ERB" "-Pout=../out/erbc/eratohoymaem" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    MAIN/SHOPITEM_STR.ERB:829 语句解析错误(行:830,列:-1)SET: """が閉じられていません | TSTR:88 += @"乳头正被一旁的奴隶不断捏弄着…\@(TALENT:(TFLAG:731):134 ? 母乳也一抖一抖地喷出来… # \@"
    MAIN/SHOPITEM_STR.ERB:35 @PRINT_SHOPITEM_STR_FOOD 切片含解析失败行（函数不可用）
    MAIN/SHOP/0MAIN.ERB:1681 语句解析错误(行:1682,列:0): 变量名"item"为Emuera所使用的变量名 | #DIM item
归因：A4 字符串引号未闭合 1 处（TSTR:88，MAIN/SHOPITEM_STR.ERB:829，**无锚**）+ A4 无法识别语法 1 处（TFLAG:40，MESSAGE/MESSAGE.ERB:1685，**无锚**）；另 A3 保留名 i/input/item/name ×22。TR_* 面已有 compat 方案（本款未走补层）。
下一步：A4 登记 unknown-fork（无源码可查，待二进制取证）；A3 归 Engine Profile；TR_* 可按 akumamaid 模式补层。

### rorona（Rorona）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/Rorona/ERB" "-Pout=../out/erbc/rorona" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    DEBUG/05_MV播放.ERB:258 解析失败 | STOPBGM
    DEBUG/05_MV播放.ERB:259 解析失败 | PLAYBGM BGM_FILE
    DEBUG/05_MV播放.ERB:531 解析失败 | STOPBGM
    FUNCTION/图像/DoTween.ERB:5 语句解析错误 ... 变量名"LOCALF"为Emuera所使用的变量名 | #DIM LOCALF, 2
    FUNCTION/图像/肖像.ERB:61 解析失败 | SETVAR "HTMLS", GETVARS("HTMLS") + GETVARS(@"SAVESTR:角色肖像{COUNT}")
归因：A4 无法识别语法 1 处（LOCALS '= %UNICODE(0x2717)%'，調教関連/61_ABL_UP .ERB:289，**无锚**）；另 A3 保留名 LOCALF（仅 skia 树有，属档位相关内建变量）+ 命令/函数缺层 STOPBGM/PLAYBGM/SETVAR/GETVARS（v24 无、em/skia/cs 有，待 lane-05 能力表；PE FileVersion=1.824.0.0 但该构建无公开源码）。
下一步：A4 登记 unknown-fork；A3 与命令/函数能力表并入 Engine Profile；不建议改原语料。

### eraMaouEx（eraMaouEx）——原 A4 误判，B 修复后已 strict 重出 PASS（1.0.1+2）
- **原归因作废**：@FN,(ARG:0) 单形参外层括号写法在参考族被接受 —— em Emuera/Runtime/Script/Loader/ErbLoader.cs:610「先 Restructure 再判 VariableTerm」（cs :714-726 / skia :664-691 同形），Kotera LineParser 旧实现拒绝属**真 bug**（lane-06b 已补：剥外层成对括号，fail-closed）。
- **复编读数**：exit 1->0、解析失败切片 1->0、InvalidSharp 21->0（327 文件）；lane-09 独立 A/B 直跑 2172 切片、program.erbc 25,758,182 B sha256 7bc0de07…（与 lane-06b 之后逐字节相同）。
- **Wave2 重出（2026-12-01 22:30:05→22:32:38，153 s）**：v24_1824 / **strict**（无 compat、无 allowlist，parse_allowlist="" / degraded_slices=0）：327 文件 / 2172 切片 / 失败 0 / 解析失败 0；program.erbc 25,758,182 B sha256 7bc0de07…；APK out/eramaouex/eraMaouEx-1.0.1+2-7acef60-dirty-full-4b2913e4.apk / 1.0.1+2 / 44,251,527 B / sha256 4b2913e4…；APK 内 manifest degraded-slices = 0；zip 384 条目 testzip=None；aapt2 versionCode=2 versionName=1.0.1；引擎印章 v24_1824。
- **旧 compat 包**（1.0.0+1 / sha 7b84fded… / allow.tsv 1 条降级）已被 build_all 陈旧产物清理删除，**降级取消**。

## C 编码器缺陷（已修复并重出 PASS）：eraawt（eraAWT）

- **现象/栈（原文保留）**：解析/编译全绿（0 失败切片）后，落盘阶段崩溃。
      Exception in thread "main" com.eratw.port.core.code.ErbcEncodeException: ExpressionsArgument 的类型表与项表长度不一致
      at com.eratw.port.core.code.RecordSink.writeArgument$lambda$4(ErbcWriter.kt:900)
      at com.eratw.port.core.code.RecordSink.record(ErbcWriter.kt:732)
- **归因**：ErbcWriter / RecordSink 的 encode 不变量（ErbcWriter.kt:900 -> :732 -> :1274），非语料 / 档位问题；lane-01 修复 + lane-03 用 18 款语料×2 轮扫荡验证：encode 崩溃 1->0、OK 10->12、6 款 COMPILE_FAIL 读数零漂移；双向隔离（只换修复后 encode class -> OK，反向换回 -> 崩）锁定归因。
- **Wave2 重出（2026-12-01 22:26:28→22:29:35，187 s）**：v24_1824 / strict（无 allowlist）一次过：2394 文件 / 5606 切片 / 失败 0 / 解析失败 0；program.erbc 31,456,216 B sha256 6f31b61f…（与 lane-02 / lane-03 修复后读数逐字节一致）；APK out/eraawt/eraAWT-1.0.1+2-7acef60-dirty-full-b01e27f6.apk / 1.0.1+2 / 47,257,504 B / sha256 b01e27f6…；APK 内 manifest degraded-slices = 0；zip 388 条目 testzip=None；aapt2 versionCode=2 versionName=1.0.1；引擎印章 v24_1824。run1 的 v24 撞 mergeReleaseAssets 重复资源→em_ee 回退包（1.0.0+1 / sha 20f89b9e…）已随 retry 清理删除。

## 三处旧归因更正（Eremuera / IM / 0.22）

详见 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md（订正依据 research/eremuera.md）：

1. **「Eremuera 引擎族 / 扩展语法」= 不存在**：引擎族探针 (?i)eremuera 是对 RequireLaterEmuera 的子串误匹配（lead 已抽查同一 exe 的 ASCII/UTF-16 串确认）；目标构建无对应源码，所谓「Eremuera 专有语法」没有证据面。
2. **「IM N 处」= 子串计数误报**：旧统计把 DIM 子串计成 IM；6 份 build.log 的精确 IM token 全为 0（已复核）。本文件与 games.tsv 不再用 IM 作失败计数。
3. **「0.22 fork / 0.22 引擎」= 版本串误读**：0.22.27201 是 .NET 单文件 bundle 的 assembly fileVersion，不是引擎版本；引擎版本一律以 PE FileVersion 为准（Rorona=1.824.0.0、eraMegaten=0.2.6.0）。A4 判定依据是「无锚 / 原版同拒」，与版本串无关。

本文件原「A 类缺 TR_*」「B 类 Eremuera / Emuera 专有语法」两组标题与逐款「下一步」已按上述重写；batch/games.tsv、MANIFEST.tsv 同步订正。

## Wave1 既有包与 Wave2 重出包校验

- Wave1 既有 8 包中 7 包（eraav / erafl / erainschool / erakancolle / eraocg2 / eraqueenaplus / eratohoreverse）本波未重出，APK 字节未动，原 sha256 / 包名 / zip / AndroidManifest 校验结论**不变**。
- eraAWT 与 eraMaouEx 已在 Wave2 重出：新 APK 均 1.0.1+2，分别为 47,257,504 B / sha256 b01e27f6…、44,251,527 B / sha256 4b2913e4…（校验读数见上两节与 C:/DSH/compat-series/out/WAVE2-PACKS.md §3/§4）。
- MANIFEST.tsv 由 `python batch/manifest.py` 重算并复制到仓根，`--check` 通过：**15 行 / 10 PASS / 5 FAIL**，10 条 PASS 行的 sha256 + 字节数与实物逐条一致。
- lane-13 的 emuera.config 编码修复（严格 UTF-8 -> windows-31j 回退）影响面已核实：7 份既有 config 中**仅 akumamaid 字节变化**，其余 6 份 oldEqNew=true 零漂移 -> 无编码问题。

## 下波动作

1. A3（erasqc）交 lane-05/06 的 Engine Profile 按档收窄内建名/保留名集；A4 只剩 eramegaten 一款（erafgok / rorona / eratohoymaem 均已 PASS），登记 unknown-fork，不投入语义放宽。
2. akumamaid 真机抽样（有 adb 时，命令见 A-VERIFY §7.4）。
3. Wave2 两包（eraAWT / eraMaouEx）已 PASS 入库；当前 14/15，未成只剩 eramegaten（原版同拒）。若 Engine Profile 未来解锁它，按新 sha256 重刷 MANIFEST。

## eratohoymaem 复判（2026-12-09）

| 旧归因 | 复判 | 证据 |
|---|---|---|
| A 类「缺 eraTW `TR_*` 补齐层」 | **误判，撤销** | 全语料 1239 个 `.ERB/.ERH` 里 `\bTR_[A-Z0-9_]+\b` 命中 **0**；旧记录里的「TR_ 18」是语料自带的 `@*_TR` 定义名，不是缺符号 |
| 「A4 未知 fork、无锚」 | **部分撤销** | 3 处笔误里 2 处是明确的括号/字符串洞误写（同一函数内就有正确形态可对照）；第 3 类（21 条保留名）是原版同拒的语料 bug，可改名修好 |
| 引擎救不了 | **反转** | v24 命令面缺 `TRYCALLFORMF` / `UPDATECHECK`（`EngineProfileData.kt` 的 `V24_COMMANDS` 无此二名），换 `em_ee_1824_v22` 后失败切片 50 → 44；剩下 44 条全部由 8 份补丁清零 |

改法（全部声明式，原语料未改，哈希记在 `out/eratohoymaem/compat.txt`）：
1. `01-shopitem_str.patch`：`MAIN/SHOPITEM_STR.ERB:830` 行内条件补右括号。
2. `02-message.patch`：`MESSAGE/MESSAGE.ERB:1686` `STRLENS(%…%)` → `STRLENS(custom_button_name:button)`。
3. `03`–`08`：`item` / `name` / `i` / `input` 四个保留名按函数切片改名（`item_` / `name_` / `i_` / `input_`），17 个函数恢复可用。

验收：`编译：文件 1239 切片 44714 成功 44731 失败 0 解析失败切片 0`；APK `eratohoYMAEM-1.0.0+1-…-d4267e77.apk` 75,044,447 B；vmdbg 冒烟 load/config/probe 全绿。

---

## 已知缺陷（未修，2026-12-11 记录）：eraTW 系「口上/剧本设定」屏的页脚伪按钮点不动

**现象**（`eratwt4` / `eratwmaou` 两款复现）：进「口上/剧本设定」屏后，右侧剧本列表项可点（选中态变色正常），但页脚 `［退出］` / `［下一页］` / `［跳转首页］` 这类伪按钮点不动；`keyevent 66/62` 也无效；`BACK` 直接退回桌面。

**根因（已用工程自带 DevTools 通道在 debuggable 构建上实测，不是推测）**：

1. **引擎侧一切正常**：`chips` 里这些伪按钮全在（`#1000 origin=EXPLICIT label=［跳转首页］`、`#1100 origin=HTML label=［退出］` …）；`hits` 几何正确（`row=26 y=856 col=[0,20)=1000 …`、`row=30 y=984 col=[0,16)=1100`）；`DevTools tap 1005 1000 → 命中并提交: 0`。
2. **断点在 UI 壳的输入面板层**：输入条是底部**覆盖层**（`app/.../ShellUi.kt:1644-1650`，为规避 IME 逐帧重排刻意不占版面），浮起时盖住画布 `y≥740`，而页脚伪按钮正好在 `y=856…984`；`hits` 报 `viewH=1080 / windowRows=34` ⇒ 画布没为面板让位，那几行永远在面板底下。
3. **它为什么一直浮着**：`InputAutoOpen` 只有「浮出」（`needsTyping`），没有「收回」判据。现场序列 = `INPUTS` 问名字（无芯片 ⇒ 正确浮出）→ 交完后脚本前进到满屏可点选项页 ⇒ 条不收、输入框保持 focus，`ShellUi.kt:1338` 的 5 s 自动收（`!inputFocused`）也不触发。
4. **放大器**：右栏不列这些按钮 —— `Kotera/render/.../LeanOptionFilter.kt:59-63` 要求「屏上自带编号」，`［退出］/［跳转首页］` 都没有（`RailOptionRules.kt:63` 的 `hideUnnumbered`）⇒ 画布被盖 + 右栏不收，两条通路同时断。
5. **BACK 未接**：`MainActivity` 没有 `onBackPressed`/`OnBackPressedCallback`，`ComponentActivity` 缺省 finish ⇒ 直接回桌面。原版对应语义见 `MainWindow.cs:1415-1422`（Esc → `PressEnterKey(mesSkip:true)`），移植侧已有现成口 `GameHost.submitSkip` / `dispatchKey`。

**修法（收敛在两层，别在调用点打补丁）**：

1. `InputAutoOpen` 加**对称的收起半边**：换到 `!needsTyping` 的页面且满一个 `SETTLE_MS` ⇒ `inputVisible=false`。这一处修好所有 eraTW 系页脚伪按钮。
2. `onBackPressedDispatcher.addCallback`：面板展开先收面板；否则 `dispatchKey(KEYCODE_ESCAPE)` + `submitSkip("")` 当一次取消/回退；都没有可回退层级才 `finish()`。
3. （可选、风险更高）右栏 `hideUnnumbered` 不得藏「唯一通路」—— 先不做。

**影响面**：只影响这两款 eraTW 4.98x 系 port 的该屏操作手感，**不影响进正片与正常游玩**，故未阻塞 v1.1.2 / v1.1.3 发布。复现截图：`C:\DSH\tmp-hitreg\before-koujou2.png` 等（本地，不入仓）。
