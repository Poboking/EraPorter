# EraPorter 出包报告（2026-12-11：15/15 PASS，7 款走 Rust 编译腿）

> **历史归档说明（2026-12-26）**：原根目录 `PACK-REPORT.md` 的 2026-12-11 批次（15/15 PASS）出包报告，于 2026-12-26 归档。**该报告是单批次快照而非当前全集，当前发布清单以 [MANIFEST.tsv](../../MANIFEST.tsv) 与 [compatibility.md](../compatibility.md) 为准。**

- 候选 15 款 -> **可安装 15 款**（首次全绿；新增 eraMegaten）
- 引擎：Kotera 远端 pin **67971d55**（本地树 7309875，内容一致）；今日引擎修复见 §4
- 全部 15 包用同一引擎重出（版本号各自 `1.0.x+N` 递增）；产物归档 `out/<id>/`（不入仓），清单 `MANIFEST.tsv`
- 公开仓：https://github.com/Poboking/EraPorter ；发布：`v1.1.1-batch-20261210`（15 个 APK + MANIFEST + 冒烟报告）
- 编译腿：**rust 7 款**（eraav / eraawt / eramaouex / eraocg2 / eraqueenaplus / eratohoreverse / eratohoymaem，0.5–7.6 s）、kotlin 8 款（42–112 s）；全量重出 2 265 s（上一轮 3 377 s）
- 校验：sha256 重算、`zipfile.testzip()`、`aapt2 dump badging` 回读包名、`vmdbg` 桌面冒烟（load/config/probe）、`ports/<id>/profile.json` ↔ APK ↔ 清单三方比对（inv7）
- 声明闸：`validate_port --all` = **15 款 / FAIL 0 / WARN 0**；`manifest --check` = 15 行核对通过

## 15 个可安装包

| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 冒烟 |
|---|---|---|---|---|---|---|---|
| id | 游戏 | 包名 | 引擎档 | 版本 | 大小 | sha256 前 12 | 编译腿 | 冒烟 |
|---|---|---|---|---|---|---|---|---|
| akumamaid | eraAkumaMaid | com.eraporter.akumamaid | v24_1824 | 1.0.8+9 | 107.5 MB | 4a48733c871c | kotlin | PASS |
| eraav | eraAV | com.eraporter.eraav | v24_1824 | 1.0.6+7 | 40.3 MB | 1349048c5082 | rust | PASS |
| eraawt | eraAWT | com.eraporter.eraawt | v24_1824 | 1.0.4+5 | 45.2 MB | aec7ecbe3137 | rust | PASS |
| erafgok | eraFGOK | com.eraporter.erafgok | v24_1824 | 1.0.3+4 | 78.8 MB | 95f98d458593 | kotlin | PASS |
| erafl | eraFL | com.eraporter.erafl | em_ee_1824_v22 | 1.0.8+9 | 61.7 MB | f35d89720aff | kotlin | PASS |
| erainschool | eraInSchool | com.eraporter.erainschool | v24_1824 | 1.0.3+4 | 49.7 MB | ae98e3df3257 | kotlin | PASS |
| erakancolle | eraKanColle | com.eraporter.erakancolle | v24_1824 | 1.0.4+5 | 75.1 MB | 02adc966054f | kotlin | PASS |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | v24_1824 | 1.0.4+5 | 42.3 MB | cd1c03397f32 | rust | PASS |
| eramegaten | eraMegaten | com.eraporter.eramegaten | em_ee_1824_v22 | 1.0.2+3 | 220.8 MB | 7b03250e46a3 | kotlin | PASS |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | em_ee_1824_v22 | 1.0.3+4 | 194.3 MB | 38c8cf97025f | rust | PASS |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueena | v24_1824 | 1.0.4+5 | 42.5 MB | 4bda453813cc | rust | PASS |
| erasqc | eraSQC | com.eraporter.erasqc | em_ee_1824_v22 | 1.0.3+4 | 165.8 MB | 380cabaf46f8 | kotlin | PASS |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | v24_1824 | 1.0.9+10 | 45.8 MB | 7fc7a0e7f81d | rust | PASS |
| eratohoymaem | eratohoYMAEM | com.eraporter.eratohoymaem | em_ee_1824_v22 | 1.0.2+3 | 71.6 MB | a9f9293ca581 | rust | PASS |
| rorona | Rorona | com.eraporter.rorona | em_ee_1824_v22 | 1.0.3+4 | 198.7 MB | 16db2fbb018c | kotlin | PASS |

## 1. 本轮工作（2026-12-10）

### 1.1 Rust 编译腿接入（`docs/RUST-CHAIN.md`）

- 接收上游 PERF-12/13 全部优化（mimalloc 全局分配器、段 3 分片 + 归并并行、内容寻址增量），并保留 Kotera 独有四项：`--engine-profile` 三档门控、严格档拒落盘、`ERBCC_RS_DATA_DIR` 运行期换键表、junction 走查。
- 补齐 10 个语句族（BAR/BARL/ADDSPCHARA/CALLTRAIN/ASSERT/STRLEN/PRINT_PALAM/ONEINPUT[S]/SORTCHARA/PRINT_IMG/INPUTMOUSEKEY）+ 未定义静态 CALL 的 THROW 哨兵；缺省实参链路（收表点、`#DEFINE` 宏展开、行内注释截断）与 meta 三处（param-defaults 行过滤、宏默认值位置、`dim-config` 三层链）对齐 Kotlin。
- 新增 `--engine-report`：与 Kotlin 腿**逐字节同形**（eraAV `72be72ed` / eraQueenA+ `4b7a4dea` / yma staging `ca981f92`），打通 D11 交接，`pack --engine-config` 不再回退。
- 新增**对拍登记闸** `batch/rust-parity.tsv`：只有当本次产物三件 sha 与登记值逐字节相等时才走 Rust，否则自动回退 Kotlin 并记 `RUST_GATE_PARITY`。已登记：eraAV / eraQueenA+ / eratohoYMAEM（staging）。
- Rust 腿在 pack 前补 `corpus-patches-digest`（算法直接复用 `Kotera/devtools/rustcc_entry.py`，不抄第二份）。
- 实测（本机 8 核）：eraTW 4517 文件 Kotlin **69.5 s** vs Rust 热 **36.8 s**（1.9×）；第三方小语料 Kotlin 8.5–10.2 s vs Rust **0.6–1.0 s**（7–9×）；eraTW 四件套 `b4fc959b/37865257/10889c63` 与登记基线一致。

### 1.2 引擎/打包修复（都带 C# 锚，均有用例）

| 编号 | 缺陷 | 根因 | 修复 |
|---|---|---|---|
| A | eramegaten 装载即崩（`private-dim 声明重复`） | 同名函数多定义时把三份 `#DIM` 全写进 meta | 非事件同名取首定义、事件组按并集（维数逐维取最大）+ load-warning（`LabelDictionary.cs:73/89-119`、`ErbLoader.cs:441-451`） |
| B | eraFGOK「未定义的变量 指定カラー」 | `#DIM x = GETDEFCOLOR()` 初值未按装载期可折处理 ⇒ 整条声明被丢 | 三支取色按 `isDef` 折叠 + 三层配置链读数（`FunctionMethodCreator.cs:3656/9068`、`UserDefinedVariableData.cs:344-427`） |
| C | eraFL「VARI/VARS 不可用」 | 原版缺省 false，游戏靠随包 `setting.json` 打开，而我们的 APK 不随包它 | 按语料自适应（显式键按文件值 / 缺键且产物含 VARI·VARS ⇒ 启用并留痕 / 零命中维持 false） |
| D | eraFL「变量 I 尺寸为 0（IsForbid）」 | 函数内 `VARI I` 未遮蔽 CSV 禁用的全局 `I` | 私有声明优先（`IdentifierDictionary.cs:432-447`），全局禁令不放宽 |
| E | eraKanColle 姓名输入卡死 | 无参 `INPUT/INPUTS` 被误判为「鼠标等待」（Kotlin `null != 0L` 恒真） | `?: 0L` 对齐原版 `MouseInput = mouse != null && != 0`；壳层随后自动浮输入条 |
| F | eraFL KOJO_XML / 地图缺文件 | 打包只搬 `ERB/**/*.ERD` | 扩到 xml/txt 白名单 + 新增 `XML/` 段（`GameAssetInstaller` 七类目录） |
| G | eraQueenA+ 包名笔误 | 清单写成 `…eraqueenaplus` | 以 APK/profile 为准订正为 `…eraqueena`，并新增 **inv7 包身份闸** |

## 2. 运行期验证

模拟器 AVD `eratw_api34`（x86_64 + `libndk_translation`，arm64 包可直接装）逐包：装 → 冷启 → 首屏 → 关说明 → 新游戏 → 进正片 → 推进 1–2 次 → 截图 → 红词/app-FATAL 判定。

- 15/15 装上、冷启、进正片；app 级 FATAL 全 0；关键修复包（eraFL / eraFGOK / eraKanColle / eraMegaten）已单独复测（详见 `out/emulator-smoke2/SUMMARY.md`）。
- 判据三条：uiautomator 文本 ≥8 字符 / canvas 墨迹 ≥0.5% / 出现可点控件三选一；红词表（游戏出错、脚本错误、未定义的变量/函数、CalledFailed）命中即 FAIL；FATAL 只算被测 app pid。
- 已知取证坑：模拟器僵尸窗口会让 dump 读到别的包（`package=` 不是被测包）⇒ 该步作废；`adb uninstall` 后仍需重启模拟器才干净。

## 3. 已知限制

- eraMegaten：原版即拒的 `ArgSubscriptOnlyConst` 5 条按 degraded 清单降级为入口 THROW（正常玩法不经过）；画像合成一处行首空格由声明式补丁修正。
- Rust 腿目前只对登记对拍的 port 生效；其余 port 走 Kotlin 腿（产物与上一版一致）。
- 真机未覆盖：本机无真机，全部读数来自模拟器 + 桌面 vmdbg。

## 4. 玩家怎么装

1. 从 Release 下载对应 APK（15 个包名互不相同，可并存）；
2. 允许「安装未知应用」后点装；minSdk 21；
3. 首启会解包随包数据（大包 10–60 s），之后从标题进游戏；
4. 签名统一 `CN=eratw-android-port`（发布证书），同包名新包可覆盖升级。