# EraPorter 首批出包报告（2026-12-01；2026-12-01 Wave2 收口订正版）

- 候选 15 款 -> **可安装 11 款**（既有 8 包 + akumamaid 1.0.2+3 + Wave2 的 eraAWT 1.0.1+2；eraMaouEx 由 compat 旧包改为 strict 1.0.1+2）/ **未成 4 款**（A3×1 = erasqc；A4×3 = erafgok / eratohoymaem / eramegaten；rorona 已由声明式补丁转 PASS em_ee_1824_v22）。
- APK 归档：out/<id>/（不入公开仓）；清单：MANIFEST.tsv / out/MANIFEST.tsv
- 公开仓：https://github.com/Poboking/EraPorter（main@7acef60，Wave2 出包基线）
- 校验方法：sha256 重算、zipfile.testzip()、aapt2 dump badging 回读包名、ports/<id>/profile.json 对账
- 归因依据：C:/DSH/compat-series/verify/a-preflight-summary.md（A1/A2/A3/A4 分诊）与 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md（Eremuera / IM / 0.22 三处误报已订正）、C:/DSH/compat-series/out/WAVE2-PACKS.md（Wave2 eraAWT / eraMaouEx 重出读数与 APK 校验）。

## 10 个可安装包（校验结果）

| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 校验 |
|---|---|---|---|---|---|---|---|
| akumamaid | eraAkumaMaid | com.eraporter.akumamaid | v24_1824 | 1.0.2+3 | 107.1 MB | 3158f4cb16d2 | PASS（compat 档，11 条在册降级） |
| eraav | eraAV | com.eraporter.eraav | em_ee_1824_v22 | 1.0.0+1 | 40.0 MB | d5f7c595052b | PASS |
| eraawt | eraAWT | com.eraporter.eraawt | v24_1824 | 1.0.1+2 | 45.1 MB | b01e27f6947a | PASS（strict，degraded 0） |
| erafl | eraFL | com.eraporter.erafl | snake_4981 | 1.0.0+1 | 52.7 MB | a99d680db44d | PASS |
| erainschool | eraInSchool | com.eraporter.erainschool | em_ee_1824_v22 | 1.0.0+1 | 49.6 MB | 40aa4ac61679 | PASS |
| erakancolle | eraKanColle | com.eraporter.erakancolle | em_ee_1824_v22 | 1.0.0+1 | 74.9 MB | d6a2a8f0f0c2 | PASS |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | v24_1824 | 1.0.1+2 | 42.2 MB | 4b2913e459d7 | PASS（strict，degraded 0；旧 compat 包已删） |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | snake_4981 | 1.0.0+1 | 194.0 MB | 10e5ed714196 | PASS |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueena | v24_1824 | 1.0.0+1 | 42.4 MB | 6cbbbbfd5d2c | PASS |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | em_ee_1824_v22 | 1.0.5+6 | 45.6 MB | 7d0719130f18 | PASS |

校验结论：**11/11 条全部一致**（sha256、包名、zip、AndroidManifest 均通过）。
akumamaid 为 A 组新增：1.0.2+3 / 112,254,252 B / sha256 3158f4cb16d2…；aapt2 回读 versionCode=3 versionName=1.0.2；zip 1848 条目、testzip=None；degraded-slices 11 与 allowlist 逐条对应；引擎印章 {"schema":1,"profile":"v24_1824","engine":"v24","version":"1824+v24"}；APK 内 emuera.config 3,735 B 严格 UTF-8 / 0 个 U+FFFD；桌面 VM 用 APK 内 config 复验 TR_NAME 全绿。完整复验见 C:/DSH/compat-series/out/A-VERIFY.md。
eraAWT 为 Wave2 新增（C 修复）：1.0.1+2 / 47,257,504 B / sha256 b01e27f6…；v24_1824 strict、编译 2394 文件 / 5606 切片 / 失败 0 / 解析失败 0；zip 388 条目、testzip=None；manifest degraded-slices 0；aapt2 versionCode=2 versionName=1.0.1；引擎印章 v24_1824。
eraMaouEx 为 Wave2 重出（B 修复、取消降级）：1.0.1+2 / 44,251,527 B / sha256 4b2913e4…；v24_1824 strict、编译 327 文件 / 2172 切片 / 失败 0 / 解析失败 0；zip 384 条目、testzip=None；manifest degraded-slices 0；aapt2 versionCode=2 versionName=1.0.1；引擎印章 v24_1824；旧 1.0.0+1 compat 包（sha 7b84fded…）已删。
**Wave1 既有 8 包中 7 包校验结论不受影响**（eraMaouEx 已重出换包，其余 7 包本波未重出、APK 字节未动，重新核对 sha256 + 字节数一致）。

## 玩家怎么装

1. 把对应 <游戏>-*.apk 拷到手机（10 个包名互不相同，可并存安装）。
2. 允许「安装未知应用」，点击安装；minSdk 21（Android 5.0+），ABI arm64-v8a / armeabi-v7a。
3. 首次启动会把随包数据解包到应用私有目录（大包需等 10-60 秒），之后从标题进游戏。
4. 本批包不带自动更新、不带错误上报（--offline --no-update），是内测/直接分发用包；签名统一为发布证书（CN=eratw-android-port），同包名后续新包可覆盖升级，不同游戏互不影响。
5. akumamaid 的 11 条降级只影响 SYSTEM/SYSTEM_DEBUG.ERB 的隐藏调试入口（原版 Emuera 同样判「该函数不可用」），正常玩法路径不经过它。

## 剩余 5 款 FAIL 的新归因（A3 / A4；旧「Eremuera」口径作废）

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
| eraMaouEx | Eremuera 语法 ArgCanOnlyAssignableVar | B 修复：@FN,(ARG:0) 括号形参真 bug（参考族接受 em ErbLoader.cs:610） | **已转 PASS**（strict 1.0.1+2，降级取消） |
| eraawt | erbcc 编码器缺陷 | C：ErbcWriter/RecordSink encode 不变量（ErbcWriter.kt:900） | **已转 PASS**（1.0.1+2，strict） |


### Wave2 重出（2 款，已转 PASS）

- **eraAWT（eraAWT）**：C 类 encode 修复后 v24_1824 strict 一次过：2394 文件 / 5606 切片 / 失败 0 / 解析失败 0；APK 1.0.1+2 / 47,257,504 B / sha256 b01e27f6…；manifest degraded-slices 0；zip 388 条目 testzip=None。
- **eraMaouEx（eraMaouEx）**：B 类 LineParser 修复后 v24_1824 strict 重出、取消 compat 降级：327 文件 / 2172 切片 / 失败 0 / 解析失败 0；APK 1.0.1+2 / 44,251,527 B / sha256 4b2913e4…；manifest degraded-slices 0；zip 384 条目 testzip=None；旧 compat 包已删。
- 读数与 APK 校验证据：C:/DSH/compat-series/out/WAVE2-PACKS.md §3/§4。

### A2 原生扩展（1 款，已转 PASS）

- **akumamaid（eraAkumaMaid）**：TR_NAME 是目标自定义引擎（Emuera-Anchor.exe）的原生函数，语料 0 定义（exe 探针 utf-16-le@668702）-> 已用 ports/akumamaid/compat/COMPAT_TR.ERB 补层 + 11 条在册降级打通，**已转 PASS（1.0.2+3 已出包）**。原「缺 eraTW TR_* 补齐层」归因只描述了现象，不是根因。

### A3 档位能力（1 款）

- **erasqc（eraSQC）**：保留名冲突 —— VARS 是 Emuera 内建变量名，#DIMS VARS 被拒后 VARS = CFLAG 等 9 行判「变量名不能为空」；#DIMS 语法本身四棵参考树皆支持，**不是语法缺层**。待 lane-05/06 的 Engine Profile 按档收窄内建名/保留名集。

### A4 未知 fork 不兼容（4 款净不可修）

- **erafgok（eraFGOK）**：{ } 内表达式不是数值型 ×3（参考四树同拒：cs Lang.cs:1162 / v24 ExpressionParser.cs:157）；另 A1 缺 ERB 层 デイリー_ジャンル_その他。
- **eratohoymaem（eratohoYMAEM）**：字符串引号未闭合 1 处（TSTR:88，MAIN/SHOPITEM_STR.ERB:829，无锚）+ 无法识别语法 1 处（TFLAG:40，MESSAGE/MESSAGE.ERB:1685，无锚）；另 A3 保留名 i/input/item/name ×22。原「IM 54 / TR_ 18 / #DIMS 12」计数作废（IM 为 DIM 子串误报，TR_* 是可补的 A 类面）。
- **eramegaten（eraMegaten）**：ArgSubscriptOnlyConst ×4（CARD_BATTLE_SYSTEM.ERB:552 等，**参考四树同拒**：cs ErbLoader.cs:775 / em:617 / skia:690 / v24 ErbLoader.cs:554-559）+「@函数名(形参) 原型写法」1 处（画像合成.ERB:43，无锚）；另 A3 RESULTF 保留名、A1 缺 グラフィックID。原「IM 102 处」作废。
- **rorona（Rorona）**：无法识别语法 LOCALS '= %UNICODE(0x2717)%'（調教関連/61_ABL_UP .ERB:289，无锚）；另 A3 LOCALF 保留名（仅 skia 树有，属档位相关）+ 命令/函数缺层 STOPBGM/PLAYBGM/SETVAR/GETVARS（v24 无、em/skia/cs 有）。原「IM 9」作废；PE FileVersion=1.824.0.0 但该构建无公开源码。

### C 编码器缺陷（1 款，已修复 -> PASS）

- **eraawt（eraAWT）**：ErbcEncodeException ExpressionsArgument（ErbcWriter.kt:900 -> :732 -> :1274），非语料 / 档位问题；C 修复 + 18 款语料×2 轮扫荡：encode 崩溃 1->0、OK 10->12、6 款 COMPILE_FAIL 读数零漂移；双向隔离锁定 ErbcWriter/RecordSink。**Wave2 已 v24_1824 strict 重出：2394 文件 / 5606 切片 / 失败 0 / 解析失败 0，APK 1.0.1+2 / 47,257,504 B / sha256 b01e27f6…（degraded 0）**。

## 旧归因更正（Eremuera / IM / 0.22）

详见 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md：

1. **Eremuera**：引擎族探针 (?i)eremuera 是对 RequireLaterEmuera 的子串误匹配（已抽查同一 exe 的 ASCII/UTF-16 串确认），目标构建无对应源码 -> 不存在「Eremuera 专有语法」这一证据面。
2. **IM**：旧统计把 DIM 子串计成 IM；6 份 build.log 精确 IM token 全为 0（已复核）-> 本报告与 games.tsv 不再用 IM 作失败计数。
3. **0.22**：0.22.27201 是 .NET 单文件 bundle 的 assembly fileVersion，不是引擎版本；引擎版本以 PE FileVersion 为准（Rorona=1.824.0.0、eraMegaten=0.2.6.0）。A4 判定依据 = 无锚 / 原版同拒，与版本串无关。

## Wave1 既有包与 Wave2 重出包校验

- Wave1 既有 8 包中 7 包（eraav / erafl / erainschool / erakancolle / eraocg2 / eraqueenaplus / eratohoreverse）本波未重出，APK 字节未动，原 sha256 / 包名 / zip / AndroidManifest 校验结论**不变**。
- eraMaouEx 与 eraAWT 已在 Wave2 重出（1.0.1+2）：44,251,527 B / sha256 4b2913e4…、47,257,504 B / sha256 b01e27f6…；zip / aapt2 / degraded=0 / 引擎印章读数见上表与 WAVE2-PACKS.md §3/§4。
- MANIFEST.tsv 已按新包重刷：`python batch/manifest.py` → 15 行 / 10 PASS / 5 FAIL，`--check` 通过（10 条 PASS 行 sha256 + 字节数与实物一致）。
- lane-13 的 emuera.config 编码修复影响面核实为「仅 akumamaid」：7 份既有 config 中仅 akumamaid 字节变化，其余 6 份 oldEqNew=true 零漂移 -> 无编码问题。

## eraMaouEx strict 重出（降级已取消）

- 引擎档：v24_1824；Wave2 编译走 **strict**（无 -PcompileMode=compat、无 allowlist，parse_allowlist="" / degraded_slices=0）。
- 旧 compat 包（1.0.0+1 / sha 7b84fded… / allow.tsv 仅 1 条降级：侵略/GROUP_BATTLE.ERB:3）已被 build_all 陈旧产物清理删除；新包为 1.0.1+2 / 44,251,527 B / sha256 4b2913e4…，manifest degraded-slices = 0。
- 归因复核：原「Eremuera 专有语法」作废，根因是单形参外层括号写法 @FN,(ARG:0)（参考族接受、Kotera 旧解析器拒绝的真 bug，lane-06b 已修）；修复后 strict 0 失败（327 文件 / 2172 切片）。
- 玩家感知：新包不含降级切片，原先「该函数不可用」的 @GROUP_BATTLE 相关场合应恢复正常（读数为编译/打包级，未做真机功能回归）。

## 下一波最该先做什么

1. 引擎侧：A3 保留名按档收窄（erasqc）；A4 4 款（erafgok / eratohoymaem / eramegaten / rorona）登记 unknown-fork / 原版同拒，不投入语义放宽（无锚，放宽无依据）。
2. 玩家面：akumamaid 真机抽样（有 adb 时，命令见 A-VERIFY §7.4）；Wave2 两包（eraAWT / eraMaouEx）可做安装/启动冒烟。
3. 若后续解锁 erasqc / A4 某款，按新 sha256 重刷 MANIFEST.tsv 并更新本表。
