# EraPorter 首批出包报告（2026-12-01；2026-12-01 收口订正版）

- 候选 15 款 -> **可安装 9 款**（既有 8 + akumamaid 1.0.2+3）/ **未成 6 款**（A3×1 / A4×4 / C×1 待重出）。
- APK 归档：out/<id>/（不入公开仓）；清单：MANIFEST.tsv / out/MANIFEST.tsv
- 公开仓：https://github.com/Poboking/EraPorter（main@df9ea6d）
- 校验方法：sha256 重算、zipfile.testzip()、aapt2 dump badging 回读包名、ports/<id>/profile.json 对账
- 归因依据：C:/DSH/compat-series/verify/a-preflight-summary.md（A1/A2/A3/A4 分诊）与 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md（Eremuera / IM / 0.22 三处误报已订正）。

## 9 个可安装包（校验结果）

| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 校验 |
|---|---|---|---|---|---|---|---|
| akumamaid | eraAkumaMaid | com.eraporter.akumamaid | v24_1824 | 1.0.2+3 | 107.1 MB | 3158f4cb16d2 | PASS（compat 档，11 条在册降级） |
| eraav | eraAV | com.eraporter.eraav | em_ee_1824_v22 | 1.0.0+1 | 40.0 MB | d5f7c595052b | PASS |
| erafl | eraFL | com.eraporter.erafl | snake_4981 | 1.0.0+1 | 52.7 MB | a99d680db44d | PASS |
| erainschool | eraInSchool | com.eraporter.erainschool | em_ee_1824_v22 | 1.0.0+1 | 49.6 MB | 40aa4ac61679 | PASS |
| erakancolle | eraKanColle | com.eraporter.erakancolle | em_ee_1824_v22 | 1.0.0+1 | 74.9 MB | d6a2a8f0f0c2 | PASS |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | v24_1824 | 1.0.0+1 | 42.1 MB | 7b84fded3e6a | PASS（compat 档，下波 strict 重出） |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | snake_4981 | 1.0.0+1 | 194.0 MB | 10e5ed714196 | PASS |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueena | v24_1824 | 1.0.0+1 | 42.4 MB | 6cbbbbfd5d2c | PASS |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | em_ee_1824_v22 | 1.0.5+6 | 45.6 MB | 7d0719130f18 | PASS |

校验结论：**9/9 条全部一致**（sha256、包名、zip、AndroidManifest 均通过）。
akumamaid 为本波新增：1.0.2+3 / 112,254,252 B / sha256 3158f4cb16d2…；aapt2 回读 versionCode=3 versionName=1.0.2；zip 1848 条目、testzip=None；degraded-slices 11 与 allowlist 逐条对应；引擎印章 {"schema":1,"profile":"v24_1824","engine":"v24","version":"1824+v24"}；APK 内 emuera.config 3,735 B 严格 UTF-8 / 0 个 U+FFFD；桌面 VM 用 APK 内 config 复验 TR_NAME 全绿。完整复验见 C:/DSH/compat-series/out/A-VERIFY.md。
**既有 8 包的校验结论不受影响**（本波未重出，APK 字节未动；重新核对 9/9 sha256 + 字节数一致），理由见下文「既有 8 包」节。

## 玩家怎么装

1. 把对应 <游戏>-*.apk 拷到手机（9 个包名互不相同，可并存安装）。
2. 允许「安装未知应用」，点击安装；minSdk 21（Android 5.0+），ABI arm64-v8a / armeabi-v7a。
3. 首次启动会把随包数据解包到应用私有目录（大包需等 10-60 秒），之后从标题进游戏。
4. 本批包不带自动更新、不带错误上报（--offline --no-update），是内测/直接分发用包；签名统一为发布证书（CN=eratw-android-port），同包名后续新包可覆盖升级，不同游戏互不影响。
5. akumamaid 的 11 条降级只影响 SYSTEM/SYSTEM_DEBUG.ERB 的隐藏调试入口（原版 Emuera 同样判「该函数不可用」），正常玩法路径不经过它。

## 原 7 款 FAIL + eraMaouEx 的新归因（A2 / A3 / A4 / C；旧「Eremuera」口径作废）

归因口径：A1 = 语料缺 ERB 层；A2 = 原生扩展（目标自定义引擎 exe 原生符号，compat 补层可解）；A3 = 档位能力（命令 / 保留名 / 内建名，需 Engine Profile 按档收窄）；A4 = 未知 fork 不兼容（无锚 / 原版同拒，净不可修）；C = erbcc 编码器缺陷。逐款证据见 FAILURES.md。

### 归因总表

| 游戏 | 原归因（作废） | 新归因 | 状态 |
|---|---|---|---|
| akumamaid | 缺 eraTW TR_* 补齐层 | A2 原生扩展（TR_NAME；exe 原生符号）-> compat 补层 + 11 条在册降级 | **已转 PASS**（1.0.2+3） |
| erasqc | Eremuera 专有语法 #DIMS VARS | A3 保留名冲突（VARS 是 Emuera 内建名；#DIMS 四树皆支持） | 待 Engine Profile 按档收窄 |
| erafgok | 缺 TR_* 补齐层 | A4 { } 表达式非数值型 ×3（四树同拒）+ A1 缺 デイリー_ジャンル_その他 | 净不可修（A1 可另立项补层） |
| eratohoymaem | TR_* + Eremuera 语法 IM 54 | A4 字符串引号未闭合 + 无法识别语法（无锚）+ A3 保留名 ×22 | 净不可修 |
| eramegaten | Eremuera ArgSubscriptOnlyConst + IM 102 | A4 ArgSubscriptOnlyConst（四树同拒）+ 原型写法（无锚）+ A3 RESULTF | 净不可修 |
| rorona | Eremuera 扩展命令 + IM 9 | A4 LOCALS 语法（无锚）+ A3 LOCALF + 命令/函数缺层 | 净不可修 |
| eraMaouEx | Eremuera 语法 ArgCanOnlyAssignableVar | B 修复：@FN,(ARG:0) 括号形参真 bug（参考族接受 em ErbLoader.cs:610） | **已转 OK**（下波 strict 重出） |
| eraawt | erbcc 编码器缺陷 | C：ErbcWriter/RecordSink encode 不变量（ErbcWriter.kt:900） | 已修，待重出 |


### A2 原生扩展（1 款，已转 PASS）

- **akumamaid（eraAkumaMaid）**：TR_NAME 是目标自定义引擎（Emuera-Anchor.exe）的原生函数，语料 0 定义（exe 探针 utf-16-le@668702）-> 已用 ports/akumamaid/compat/COMPAT_TR.ERB 补层 + 11 条在册降级打通，**已转 PASS（1.0.2+3 已出包）**。原「缺 eraTW TR_* 补齐层」归因只描述了现象，不是根因。

### A3 档位能力（1 款）

- **erasqc（eraSQC）**：保留名冲突 —— VARS 是 Emuera 内建变量名，#DIMS VARS 被拒后 VARS = CFLAG 等 9 行判「变量名不能为空」；#DIMS 语法本身四棵参考树皆支持，**不是语法缺层**。待 lane-05/06 的 Engine Profile 按档收窄内建名/保留名集。

### A4 未知 fork 不兼容（4 款净不可修 + eraMaouEx 误判已转 OK）

- **erafgok（eraFGOK）**：{ } 内表达式不是数值型 ×3（参考四树同拒：cs Lang.cs:1162 / v24 ExpressionParser.cs:157）；另 A1 缺 ERB 层 デイリー_ジャンル_その他。
- **eratohoymaem（eratohoYMAEM）**：字符串引号未闭合 1 处（TSTR:88，MAIN/SHOPITEM_STR.ERB:829，无锚）+ 无法识别语法 1 处（TFLAG:40，MESSAGE/MESSAGE.ERB:1685，无锚）；另 A3 保留名 i/input/item/name ×22。原「IM 54 / TR_ 18 / #DIMS 12」计数作废（IM 为 DIM 子串误报，TR_* 是可补的 A 类面）。
- **eramegaten（eraMegaten）**：ArgSubscriptOnlyConst ×4（CARD_BATTLE_SYSTEM.ERB:552 等，**参考四树同拒**：cs ErbLoader.cs:775 / em:617 / skia:690 / v24 ErbLoader.cs:554-559）+「@函数名(形参) 原型写法」1 处（画像合成.ERB:43，无锚）；另 A3 RESULTF 保留名、A1 缺 グラフィックID。原「IM 102 处」作废。
- **rorona（Rorona）**：无法识别语法 LOCALS '= %UNICODE(0x2717)%'（調教関連/61_ABL_UP .ERB:289，无锚）；另 A3 LOCALF 保留名（仅 skia 树有，属档位相关）+ 命令/函数缺层 STOPBGM/PLAYBGM/SETVAR/GETVARS（v24 无、em/skia/cs 有）。原「IM 9」作废；PE FileVersion=1.824.0.0 但该构建无公开源码。
- **eraMaouEx（eraMaouEx）——原 A4，B 修复后已转 OK**：原归因「Eremuera 语法 ArgCanOnlyAssignableVar」系误判；根因是单形参外层括号写法 @FN,(ARG:0)，参考族接受（em Emuera/Runtime/Script/Loader/ErbLoader.cs:610 先 Restructure 再判 VariableTerm），Kotera LineParser 旧实现拒绝属真 bug（lane-06b 已补）。复编读数：exit 1->0、解析失败 1->0、InvalidSharp 21->0、2172 切片、program.erbc 25,758,182 B sha256 7bc0de07…。现 1.0.0+1 compat 包可用（仅侵略/GROUP_BATTLE.ERB:3 一条降级），**下波可取消降级、strict 重出**。

### C 编码器缺陷（1 款，已修待重出）

- **eraawt（eraAWT）**：ErbcEncodeException ExpressionsArgument（ErbcWriter.kt:900 -> :732 -> :1274），非语料 / 档位问题；C 修复 + 18 款语料×2 轮扫荡：encode 崩溃 1->0、OK 10->12、6 款 COMPILE_FAIL 读数零漂移；双向隔离锁定 ErbcWriter/RecordSink。**修复后可 0 失败编译，但本轮未出包 -> 待下波重出**。

## 旧归因更正（Eremuera / IM / 0.22）

详见 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md：

1. **Eremuera**：引擎族探针 (?i)eremuera 是对 RequireLaterEmuera 的子串误匹配（已抽查同一 exe 的 ASCII/UTF-16 串确认），目标构建无对应源码 -> 不存在「Eremuera 专有语法」这一证据面。
2. **IM**：旧统计把 DIM 子串计成 IM；6 份 build.log 精确 IM token 全为 0（已复核）-> 本报告与 games.tsv 不再用 IM 作失败计数。
3. **0.22**：0.22.27201 是 .NET 单文件 bundle 的 assembly fileVersion，不是引擎版本；引擎版本以 PE FileVersion 为准（Rorona=1.824.0.0、eraMegaten=0.2.6.0）。A4 判定依据 = 无锚 / 原版同拒，与版本串无关。

## 既有 8 包校验结论不受影响

- 既有 8 包（eraav / erafl / erainschool / erakancolle / eramaouex / eraocg2 / eraqueenaplus / eratohoreverse）的 sha256、包名、zip、AndroidManifest 校验结论**不变**：本波未重出这 8 包，APK 字节未动；MANIFEST.tsv 重算核对 9/9 sha256 + 字节数一致。
- lane-13 的 emuera.config 编码修复影响面核实为「仅 akumamaid」：7 份既有 config 中仅 akumamaid 字节变化，其余 6 份 oldEqNew=true 零漂移；eraFL / eraInSchool 的 config 本来就是 UTF-8 BOM 正常形态 -> 既有 8 包无编码问题，不需要重出。
- 下一波若为 eraMaouEx（取消降级）与 eraAWT（C 修复）重出，将产生新 APK，届时按新 sha256 更新 MANIFEST.tsv。

## eraMaouEx 的 compat 降级说明（归因已订正）

- 引擎档：v24_1824；编译走 -PcompileMode=compat -PallowParseFailures=out/eramaouex/allow.tsv（出包追加 --allow-degraded-corpus）。
- 允许降级的失败切片只有 1 条：侵略/GROUP_BATTLE.ERB:3（函数形参只能是可赋值变量，ArgCanOnlyAssignableVar）。
- **归因已订正**：这不是「Eremuera 专有语法」，而是单形参外层括号写法 @FN,(ARG:0) —— 参考族接受、Kotera 旧解析器拒绝的真 bug；lane-06b 补丁后 strict 已可 0 失败（见上）。compat 包是修复前产物，下波重出 strict 包后此降级取消。
- 玩家感知：当前包安装、启动、存档不受影响；只有调用 @GROUP_BATTLE 相关功能的场合会看到「该函数不可用」类报错/该功能不生效，其余正常。

## 下一波最该先做什么

1. **eraAWT 重出**（C 已修，可 0 失败编译）。
2. **eraMaouEx strict 重出**（B 已修，取消 allow.tsv 降级）。
3. 引擎侧：A3 保留名按档收窄（erasqc 等）；A4 4 款登记 unknown-fork / 原版同拒，不投入语义放宽（无锚，放宽无依据）。
4. 玩家面：akumamaid 真机抽样（有 adb 时，命令见 A-VERIFY §7.4）。
