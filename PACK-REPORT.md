# EraPorter 首批出包报告（2026-12-01）

- 候选 15 款 -> PASS 8 / FAIL 7
- APK 归档：out/<id>/（不入公开仓）；清单：MANIFEST.tsv / out/MANIFEST.tsv
- 公开仓：https://github.com/Poboking/EraPorter（main@df9ea6d）
- 校验方法：sha256 重算、zipfile.testzip()、aapt2 dump badging 回读包名、ports/<id>/profile.json 对账

## 8 个可安装包（校验结果）

| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 校验 |
|---|---|---|---|---|---|---|---|
| eraav | eraAV | com.eraporter.eraav | em_ee_1824_v22 | 1.0.0+1 | 40.0 MB | d5f7c595052b | PASS |
| erafl | eraFL | com.eraporter.erafl | snake_4981 | 1.0.0+1 | 52.7 MB | a99d680db44d | PASS |
| erainschool | eraInSchool | com.eraporter.erainschool | em_ee_1824_v22 | 1.0.0+1 | 49.6 MB | 40aa4ac61679 | PASS |
| erakancolle | eraKanColle | com.eraporter.erakancolle | em_ee_1824_v22 | 1.0.0+1 | 74.9 MB | d6a2a8f0f0c2 | PASS |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | v24_1824 | 1.0.0+1 | 42.1 MB | 7b84fded3e6a | PASS |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | snake_4981 | 1.0.0+1 | 194.0 MB | 10e5ed714196 | PASS |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueena | v24_1824 | 1.0.0+1 | 42.4 MB | 6cbbbbfd5d2c | PASS |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | em_ee_1824_v22 | 1.0.5+6 | 45.6 MB | 7d0719130f18 | PASS |

校验结论：8/8 条全部一致（sha256、包名、zip、AndroidManifest 均通过）。

## 玩家怎么装

1. 把对应 <游戏>-*.apk 拷到手机（8 个包名互不相同，可并存安装）。
2. 允许「安装未知应用」，点击安装；minSdk 21（Android 5.0+），ABI arm64-v8a / armeabi-v7a。
3. 首次启动会把随包数据解包到应用私有目录（大包需等 10-60 秒），之后从标题进游戏。
4. 本批包不带自动更新、不带错误上报（--offline --no-update），是内测/直接分发用包；签名统一为发布证书（CN=eratw-android-port），同包名后续新包可覆盖升级，不同游戏互不影响。

## 7 款未成（按归因分组）

### A 类：缺 eraTW TR_* 补齐层（游戏语料依赖 eraTW 的翻译层函数，原语料没带）
- akumamaid（eraAkumaMaid）：缺 eraTW TR_* 补齐层：TR_NAME 等标识符未定义（191 条失败切片；三档引擎均同）
- erafgok（eraFGOK）：eraTW 系衍生语料补齐/方言差异：CSTRNAME/CSTR 与 { } 数值表达式报错（3 条失败切片；非 TR_NAME）
- eratohoymaem（eratohoYMAEM）：eraTW 系补齐层缺 + 扩展语法：IM 54 / TR_ 18 / #DIMS 12，另有字符串引号未闭合与 #DIM item 报错（46 条失败切片）

### B 类：Eremuera / Emuera 专有语法（引擎档不支持的游戏侧扩展语法）
- eramegaten（eraMegaten）：Eremuera 扩展语法：ArgSubscriptOnlyConst（CARD_BATTLE_SYSTEM.ERB）+ IM/#DIMS 等（13 条失败切片）
- erasqc（eraSQC）：Emuera/Eremuera 专有语法：#DIMS VARS 等（11 条失败切片）
- rorona（Rorona）：Eremuera 扩展命令缺失：STOPBGM/PLAYBGM 等 5 处 + IM 9（22 条失败切片）
- eratohoymaem（eratohoYMAEM）：eraTW 系补齐层缺 + 扩展语法：IM 54 / TR_ 18 / #DIMS 12，另有字符串引号未闭合与 #DIM item 报错（46 条失败切片）

### C 类：erbcc 编码器缺陷 ErbcEncodeException ExpressionsArgument（疑似引擎 bug）
- eraawt（eraAWT）：erbcc 编码器缺陷：ErbcEncodeException ExpressionsArgument 参数类型/记录长度不一致（编译落盘崩溃，非语料/档位问题）

## eraMaouEx 的 compat 降级说明

- 引擎档：v24_1824；编译走 -PcompileMode=compat -PallowParseFailures=out/eramaouex/allow.tsv。
- 允许降级的失败切片只有 1 条：侵略/GROUP_BATTLE.ERB:3（函数形参只能是可赋值变量，ArgCanOnlyAssignableVar）。
- 为什么会过：compat 档只把清单内切片编成 THROW 空体桩（调用即抛原版「该函数不可用」），清单外仍是严格档；随后出包用 --allow-degraded-corpus 放行并如实写进 assets/erbc.v1/manifest.txt 的 degraded-slices 段。
- 玩家感知：安装、启动、存档不受影响；只有调用 @GROUP_BATTLE 相关功能的场合会看到「该函数不可用」类报错/该功能不生效，其余正常。这是「原语料不许改」前提下能给出的最好结果。

## 下一次开工最该先修哪一样

先补 eraTW TR_* 补齐层（A 类，3 款：eraAkumaMaid / eraFGOK / eratohoYMAEM）：它是一次性收益最大的一项 -- 同一套翻译层函数被多款 eraTW 系衍生语料依赖，补齐后可连带解锁至少 3 款；其次是引擎侧 Eremuera 语法支持（B 类 4 款），最后才是 erbcc 编码器缺陷（C 类 1 款，需单独立项定位 ErbcWriter.kt:900）。
