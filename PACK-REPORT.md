# EraPorter 出包报告（2026-12-09 引擎同步版）

- 候选 15 款 -> **可安装 13 款** / **未成 2 款**
- 引擎：Kotera 子模块 pin **e290b3835**（2026-12-08 上游同步：PERF-PACK 增量、DEBUG-API P1/P2、render-jvm 下沉、desktop 帧泵），EraPorter 侧完成改名接线与裁剪档适配
- 本批全部 13 个包在 2026-12-09 用同一引擎 pin 重出，版本号统一为 `1.0.x+N` 递增口径
- APK 归档：`out/<id>/`（不入公开仓）；清单：`MANIFEST.tsv` / `out/MANIFEST.tsv`
- 公开仓：https://github.com/Poboking/EraPorter
- 校验方法：sha256 重算、zipfile.testzip()、aapt2 dump badging 回读包名、vmdbg 桌面 VM 冒烟（load/config/probe 三项）、ports/<id>/profile.json 对账

## 13 个可安装包

| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 校验 |
|---|---|---|---|---|---|---|---|
| akumamaid | eraAkumaMaid | com.eraporter.akumamaid | v24_1824 | 1.0.3+4 | 107.2 MB | 579922fe8d52 | PASS |
| eraav | eraAV | com.eraporter.eraav | v24_1824 | 1.0.1+2 | 40.2 MB | c98f73cbd0e7 | PASS |
| eraawt | eraAWT | com.eraporter.eraawt | v24_1824 | 1.0.2+3 | 45.1 MB | 5011fd968416 | PASS |
| erafgok | eraFGOK | com.eraporter.erafgok | v24_1824 | 1.0.1+2 | 78.7 MB | 54f4dc68a942 | PASS |
| erafl | eraFL | com.eraporter.erafl | em_ee_1824_v22 | 1.0.1+2 | 52.8 MB | ec37ac3dd0ac | PASS |
| erainschool | eraInSchool | com.eraporter.erainschool | v24_1824 | 1.0.1+2 | 49.7 MB | e5c18141c4ca | PASS |
| erakancolle | eraKanColle | com.eraporter.erakancolle | v24_1824 | 1.0.1+2 | 75.1 MB | 0da46453318e | PASS |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | v24_1824 | 1.0.2+3 | 42.3 MB | 18ff935085d4 | PASS |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | em_ee_1824_v22 | 1.0.1+2 | 194.2 MB | 502ab5b5a073 | PASS |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueenaplus | v24_1824 | 1.0.1+2 | 42.5 MB | 76ead6026260 | PASS |
| erasqc | eraSQC | com.eraporter.erasqc | em_ee_1824_v22 | 1.0.1+2 | 165.7 MB | 5e66382f33fb | PASS |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | v24_1824 | 1.0.6+7 | 45.7 MB | 65a56afbf4ca | PASS |
| rorona | Rorona | com.eraporter.rorona | em_ee_1824_v22 | 1.0.1+2 | 198.7 MB | 6cf83365a4e3 | PASS |

校验结论：13/13 条一致（sha256、包名、zip 结构、AndroidManifest 均通过，并全部通过 vmdbg 冒烟）。

## 本批引擎档变化（4 款，需知悉）

新引擎把若干语料在**更接近原版**的档位上就编译通过了，批量流水线按 engine_try 顺序取首个通过档，于是这 4 款的最终档位比上一版前移：

| id | 上一版档位 | 本版档位 |
|---|---|---|
| erafl | snake_4981 | em_ee_1824_v22 |
| erainschool | em_ee_1824_v22 | v24_1824 |
| erakancolle | em_ee_1824_v22 | v24_1824 |
| eraocg2 | snake_4981 | em_ee_1824_v22 |

这不是判据放宽导致的误通过：编译为 strict 档 0 失败，且每款都跑过 vmdbg 冒烟（加载 + 配置 + 真实函数探针）。若要强行锁回旧档位，把 `batch/games.tsv` 的 `engine_try` 首项改成旧档再重出即可。

## 未成的 2 款

- **eramegaten**（eraMegaten）：FAIL:A4 —— 详见 `FAILURES.md` 的复现命令与原始报错
- **eratohoymaem**（eratohoYMAEM）：FAIL:A4 —— 详见 `FAILURES.md` 的复现命令与原始报错

两款在 2026-12-09 用新引擎（v24_1824 档）复测，仍然编译失败、报错签名与上一版一致：eramegaten 是 `ArgSubscriptOnlyConst`（原版 emuera 四树同拒）+ 全量符号表差异；eratohoymaem 是引号未闭合 + 保留名 + `STRLENS %…%`。属语料侧缺陷/unknown-fork，不是引擎或流水线问题。

## 玩家怎么装

1. 把对应 `<游戏>-*.apk` 拷到手机（各包名互不相同，可并存安装）。
2. 允许「安装未知应用」后点击安装；minSdk 21（Android 5.0+），ABI arm64-v8a / armeabi-v7a。
3. 首次启动会把随包数据解包到应用私有目录（大包需等 10-60 秒），之后从标题进游戏。
4. 本批包是内测/直接分发用：`--offline`（关闭崩溃上报）、`--no-update`（关闭自动更新）；签名统一为发布证书（CN=eratw-android-port），同包名新包可覆盖升级。

## 下一波

1. 真机抽样：13 个包各抽 1 台设备验证启动与首个事件（本机无设备，桌面 VM 冒烟已过）。
2. eratohoymaem 的 TR_* 补齐层可按 akumamaid 模式试一次（唯一还有戏的一款）。
3. eramegaten 登记为已知限制（原版同拒，不投入语义放宽）。
