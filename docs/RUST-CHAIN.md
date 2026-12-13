# Rust 编译链（erbcc-rs）在 EraPorter 上的现状

> 结论先行（2026-12-10 修订）：**编译腿已进生产、可切换**。`batch/build_all.py` 新增
> `--compiler {auto,rust,kotlin}`（缺省 `auto` = 优先 Rust、失败/交接不了自动回退 Kotlin），
> 语料编译这一段的产物已经与 Kotlin 腿**逐字节等**（eraTW 4,517 文件红线
> `b4fc959b/37865257/10889c63` 复现，见 §4）。**还剩三块没换**：语句族未补齐的语料
> 会撞 Rust 的 fail-closed 闸（§5.1）、allowlist 在册的 4 款要的 compat 档（§5.2）、
> 以及整链 `compile→pack` 缺 `--engine-report` 交接（§5.3）。
>
> 已合入的基础件：Kotera `7d2a3b6`（上游 PERF-12/13：mimalloc、段 3 分片并行、内容寻址
> 增量）+ 本仓侧 `--engine-profile` 三档门控 / 严格档判决 / `ERBCC_RS_DATA_DIR` 键表热插 /
> junction 走查（`b2d7d79`、`7d2a3b6`）。

## 1. 上游是什么状态

- Kotera `tools/erbcc-rs` 是完整的 Rust 编译器（含 `incremental.rs` 内容寻址增量、mimalloc）。
- `Kotera/devtools/rustcc_entry.py` 是上游默认编译入口（R9-F 起默认链不起 JVM，
  `--legacy-kotlin` 是应急/对拍档）。
- Rust CLI 是 Kotlin CLI 的**声明式子集**（见 `tools/erbcc-rs/src/cli.rs` 头注与
  `tests/data/rust-scan/usage-subset.tsv`）：`--mode compat` + `--allow-parse-failures`
  仍缺（§5.2）；`--engine-report` 仍缺（§5.3）；`--engine-profile` 已补（见 §3）。
- `batch/build_all.py` 只把 Rust 腿当**可回退的加速档**：二进制/键表/JDK/compat 档任何一样
  不满足，整链照旧走 Kotlin 出包（§7）。

## 2. 2026-12-09 补的第一批（Kotera `b2d7d79`，已推上游）

| 缺口 | 现象 | 改法 |
|---|---|---|
| 冻结排序键表 `include_str!` 进二进制 | 第三方语料文件名不在表内 ⇒ 启动 0.2s panic（`missing-collation-key`） | `ERBCC_RS_DATA_DIR` 指向的目录里有 `ja-jp-collation-keys.tsv` 就用它，否则回退出厂表 |
| 走查不认目录链接 | EraPorter 的 staging 子目录是 junction ⇒ 869 个文件只看到根层 1 个 | `walk_sorted` 对重解析点再 `fs::metadata` 跟随判类型 |

生成语料专用键表（复用上游生成器，10 秒级）：

```powershell
pwsh -File Kotera/tools/erbcc-rs/gen/dump-load-order.ps1 `
  -CorpusRoot <游戏根>\ERB `
  -ErbccInstallDist Kotera/tools/erbcc/build/install/erbcc `
  -JdkHome $env:JAVA_HOME `
  -OutDir C:\tmp\erbcc-data-<id>
```

再 `$env:ERBCC_RS_DATA_DIR='C:\tmp\erbcc-data-<id>'` 跑 Rust 腿即可。

## 3. `--engine-profile`：数据链与三处生效点

### 3.1 名单从哪来（不抄第二份）

```
specs/engine-profiles.input.yaml + reference/*.cs
  ── Kotera/devtools/gen_engine_profiles.py ──▶  core-vm/.../compat/EngineProfileData.kt
  ── Kotera/devtools/gen_engine_profile_rs.py ─▶  tools/erbcc-rs/data/engine-profiles.tsv
  ── include_str! ──▶  src/engine_profile.rs（PROFILES）
```

上游权威要吃 `<ERATW_ROOT>/reference/` 下的 C# 参考树，只在生成机上；Rust 腿的构建、
CI、第三方复现都拿不到。故 Rust 侧从**已提交的 Kotlin 生成物**投影，
`gen_engine_profile_rs.py --check` 是这条链的闸（Kotlin 生成物动了而 TSV 没重出即红）。

随仓表读数：**3 档 / 函数 775 / 命令 894 / 端口扩展 25**。

### 3.2 三处生效点

| 面 | Kotlin | Rust |
|---|---|---|
| 行首命令 | `CorpusCompile.kt:875-914` 预识别：行首名不在「命令 ∪ 函数 ∪ 端口扩展 ∪ 结构码 ∪ 语料用户函数名」内，先试赋值两段式，读不出赋值符即解析失败 | `StmtParser::parse_code_line` 内联同一判决（`stmt.rs` 的行首门控） |
| 函数面 | `EngineSurface`：被裁名从内建表摘掉，落「未定义的函数」 | 判据已写（`LooseTables::blocked_by_profile`）但**暂不硬拒**，理由见 §3.4 |
| 方言 | `DIALECT`：字符串比较口径 / `NAME` 族关键字路由 / `MASTENAME` 归属 | 三串已进 TSV 的 `target` 段，尚未接消费点 |

结构码 `__NULL__` / `SET` / `METHOD` 任何档位恒放行（编译器骨架，不是引擎能力）。

### 3.3 严格档：解析失败不再被吞

Rust 链原来把「解析失败」和「本版没实现的语句」一起灌进 `note_unsupported`：
切片照样发射、退出码照样 0，产物却少了几条语句。**这是比缺档位更危险的静默缺陷** ——
`--engine-profile` 挡下的行会「安静地消失」。

现在：`Unit::parse_fails` 单独记账，收尾处判死（`ERBCC_RS_ALLOW_SKIP=1` 仅为对拍放行）：

```
错误: 严格档拒落盘：3 个切片解析失败（Kotlin strict 同判决，不落任何产物）。逐条 ↓
MAIN/SYSTEM/IMAGE.ERB · GET_KOJO_IMAGE_FACE: 解析失败 1 条，首条 MAIN/SYSTEM/IMAGE.ERB:262: …
MAIN/SYSTEM/IMAGE.ERB · GET_KOJO_IMAGE_MOUSEOVER_FACE: 解析失败 1 条，首条 …:287: …
MAIN/SYSTEM/TITLE.ERB · CHECK_UPDATE: 解析失败 1 条，首条 …:185: …
```

### 3.4 一个必须记住的语义坑：函数面不能硬拒

eratohoymaem 在 v24 档下，语料里有 3 处 `EXISTFUNCTION(...)`（v24 不声明该内建）。
Kotlin **没有**在它们身上失败 —— 它把未知函数照旧发射（`CorpusCompile.kt:1468-1480`
还会给静态 `_CALL` 目标补 0 参空体桩），只在 `TRYCALLFORMF` / `UPDATECHECK` 三处
**行首命令**上报解析失败。

所以 Rust 若在 `resolve_function` 里对被裁名返 `None`，会多挡 3 个切片（实测 6 unit
vs Kotlin 的 3 行），失败集合对不上。**当前策略：行首命令面硬门控，函数面先按既有宽松档
兜底；等 0 参空体桩那条腿补齐后再按档位收口。**

## 4. 实测（本机 8 核 Windows / cargo release）

### 4.1 红线：eraTW 4.981（EAGLOV3）`--engine-profile snake_4981` —— 四件套逐字节等

语料 `C:\DSH\eratw-安卓移植计划\eraTW4.981-261116-EAGLOV3\ERB`，清单 `source-files 4517`、
`source-units 122,288`、`.erb` 排序键 4,300 条：

| 产物 | 字节 | sha256 |
|---|---|---|
| `program.erbc` | 402,869,754 | `b4fc959b3b6c049b3ccc462d5a66f4f017a5e57b8c2c51c89d4df63c20db17b2` |
| `program.meta` | 62,671,534 | `37865257681d6ce50e6239e95f49548e4c70b36350c6488dede55061841e08e9` |
| `program.stmt.idx` | 8,204,692 | `10889c63cd2e740452d2cf14c2fe4309cef923a2fbe93e0fb3426d1100674d01` |

**与登记基线全等**（`b4fc959b/37865257/10889c63`），且与 **Kotlin 腿 69.5 s** 出的是同一份
（2026-12-10 14:5x 实测：Kotlin 全量 69.5 s → 同三件 sha；Rust 热 36.8 s ⇒ 8 核实测约 1.9x，
16 核机上才吃得满 PERF-12 的 19–24 s 档）。墙钟：EPYC/8 核本机 冷 72.9 s / 热 36.8 s；
2026-12-10 两轮复跑读数 92.8 s（冷，键表刚落）/ 46.2 s、49.1 s（热，`erbcc.exe` sha `4650a4ad…`），
形状一致（负载不同有 ±20% 抖动）。key 表生成器本身 10–40 s（一次，之后命中
`build/erbcc-rs-data/<sha16>/` 缓存不再跑）。

### 4.2 第三方语料：编译腿撞闸的实测分布（2026-12-10）

| 语料（档位） | Rust 腿 | Kotlin 腿 | 结论 |
|---|---|---|---|
| eraQueenA+（`v24_1824`） | **exit 0，2.0–2.7 s**；`0e2b32ad/d7991338/74a44117/2fb1eded` | exit 0，18.8 s；**同四件套** | **逐字节相同**（含 meta）⇒ 档位零过滤 + 语句族补齐都成立 |
| eratohoymaem（staging，`em_ee_1824_v22`） | exit 0，10–12 s；`5d5a20fa/…/c8ea6c44`，1,194,229 指令 | exit 0，22.5 s；同 erbc/idx | **erbc 与 stmt.idx 逐字节相同**；`program.meta` 仍差 241 B（`param-defaults` 段，见 §5.1） |
| eraMaouEx（`v24_1824`） | exit 0；erbc 25,758,302（`6a62abc5…`）vs Kotlin 25,758,182（+120 B） | exit 0：`7bc0de07/…` | 语句族已过；meta −2,006 B 与 +120 B 同源（`param-defaults`） |
| eraAV（`v24_1824`，strict） | **exit 0，1.9 s**；erbc / stmt.idx 与 Kotlin 逐字节等 | exit 0：`11b1e600/55f1194b/c4c701cc/2c31fc91` | 只剩 `program.meta` 的 `param-defaults` 段（旧归因写的 `load-warnings` 已证伪：两腿都是 0 条） |
| eraAkumaMaid（staging，含 junction） | 25.5 s | 62.9 s | 2.5x |

闸是**快速失败**（collection 之后就退出），代价 1–3 s，所以「先试一次 Rust 再回退」很便宜 ——
这正是 `--compiler auto` ④ 的判据来源（撞过的语料记进 `build/erbcc-rs-data/leg-cache.json`，
同一二进制不再重试；换二进制自动作废重试，eraAV 就是这样从「撞闸」转成「编得过」的）。

### 4.3 eraAV 四件套对拍（`v24_1824`，strict，`erbcc.exe` sha `4650a4ad…`）

| 件 | Rust | Kotlin | 结论 |
|---|---|---|---|
| `program.erbc` | 14,873,366 B / `11b1e600…` | 同 | **逐字节等** |
| `program.stmt.idx` | 383,688 B / `c4c701cc…` | 同 | **逐字节等** |
| `manifest.txt` | `3ce18f06…` | `2c31fc91…` | 仅 `artifact erbc.v1/program.meta` 那一行的字节数/哈希不同（其余 499 行全等：source 哈希、`program instructions/statements/functions/…`、`native-plugins`、`const-overrides` 全等） |
| `program.meta` | 504,684 B / `90d53144…` | 504,863 B / `55f1194b…` | **首差 @421,412**：`load-warnings` 段 —— Rust `load-warnings 0`，Kotlin `load-warnings 1` + `load-warn "MISSION/EXMISSIONC/MISSION_203_塊利亜與克萊絲.erb" 149 "函数\"@MISSION_RECEIVE_150\"已经被定义过(…)`（重复定义告警；差 179 B 就是这一条） |

结论：**代码面（指令/语句/表达式/串/常量）+ 语句索引完全一致**，残留差异只在
「装载期告警」这条诊断面（Rust 目前不产重复定义告警）。这条是 diag 缺口，不是产物语义缺口，
已在 §5.5 记账。

## 5. 换链还差什么（2026-12-10 现状，按优先级）

### 5.1 语句族已补齐；剩下的是 `param-defaults` 与两条诊断面

2026-12-10 已接 **10 族**（Kotera `41fbf18`/`a728ff1`）：`BAR` / `BARL` / `ADDSPCHARA` /
`CALLTRAIN` / `ASSERT` / `STRLEN` / `PRINT_PALAM` / `ONEINPUT[S]` / `SORTCHARA` /
`PRINT_IMG` / `INPUTMOUSEKEY` + 未定义静态 CALL 的 THROW 哨兵；缺省实参链路（收表点前移到
标签行、默认值做 `#DEFINE` 宏展开、行内注释按引号外首个 `;` 截断）也已对齐，eraQueenA+ 与
eratohoymaem 的 erbc 因此逐字节相等。

剩下两处（都已有精确定位，不是「待调研」）：

0. ~~**`program.meta` 的 `param-defaults` 段**~~ —— **2026-12-13 复核：已收口，条目关闭**。
   收口提交是 12-11 整包里的 `67971d5`（「meta 三处对齐」）：① 只发「至少一位默认值折得出值」的
   函数行（Kotlin `CallDefaultsCollector` 的 `ParamDefault(expr=null)` 不入清单；此前 Rust 多出
   6 行全 `-` 的 `(-)` 空行，yma 实测 279 vs 273）；② 折出字面量的位置从 `(int v -1 -1)` 改成
   **标签行 0 基行号 + 该 token 列**（对齐 Kotlin 的 `(int v <line> <col>)`）；③ 空段/尾逗号
   `@HAS_CLOTH_TAG(..., TAGS:4 = "",)` 不算形参位，行尾不再多一个 `-`（eraFL +2 B 的来源）。
   eraFL 的装载序归因另由 `e848c28` 收口。
   **复验读数（2026-12-13，pin `1543e29f`，两腿当日同源重编）**：

   | port / 档位 | erbc | meta | stmt.idx | manifest | 结论 | 墙钟 |
   |---|---|---|---|---|---|---|
   | erafl / `em_ee_1824_v22` | 35,182,840 B | 6,214,524 B | 558,104 B | 214,568 B | 四件逐字节等 | Rust 3.2 s vs Kotlin 16.9 s（5.3x） |
   | eramaouex / `v24_1824` | 25,758,182 B | 635,948 B | 523,508 B | 33,178 B | 四件逐字节等 | Rust 1.1 s vs Kotlin 7.5 s（6.9x） |

   复验通道 = `python batch\parity_audit.py --only erafl,eramaouex --dual`（`--dual` 本轮新增，见 §9）。
   两款生产链**早已**走 Rust 腿（`build_all --dry-run` 的 auto 四条全过），本条关掉的是「与 Kotlin
   仍等」的证明债，不是「至今才切腿」。
   顺带实测（同批，未登记）：erainschool / erakancolle 四件仍不等（erbc 差 1,596 B / 70 B），
   属语句族/编码面残差，param-defaults 一处解释不了；rorona 两腿同拒（严格档解析失败）；
   eramegaten 语料根是 `eraMegaten/data`，本批未跑。
1. **`%…%` 子词里的未知函数返回型**（编号顺延，原 #2）：`%TR_NAME(ABL,"奉仕精神")%` 在本侧被折 INT，而 `% %`
   要 STR（Kotlin `FormStringTerm.kt:239-244` 同判据，但未知名兜底是 STR）⇒ 整条
   `SET`/`PRINTFORM*` 被丢（akuma 130 / fgok 3 / 裸 yma 2）。收口方向：**只在 `% %` 位置**
   对未知名按 STR 兜底，改前用 akuma 的 130 条做 A/B。
2. **重复函数定义 → meta 重复 `private-dim`**（编号顺延，原 #3；2026-12-10 由 eramegaten 抓到，属**产物缺陷**）：
   `@EVENTLOAD` 被定义 3 次时 meta 发出两行同名 `private-dim`，`BootMetadata` 读取即抛
   `BootMetaFormatException`（包能编、装不上）。Kotlin 写入侧与 Rust `meta_build.rs` 都要按
   「生效定义胜出」只发一份，并按 `load-warnings` 口径留痕；读取侧的重复校验是**正确**的闸，
   不许放宽。12-11 整包已含「重复定义私有 `#DIM` 合并」的引擎侧修复，本条待在这条线上复核。

语句族补齐后 `build/erbcc-rs-data/leg-cache.json` 里的旧记录会因 `rust_exe_sha256` 变化自动作废，
换二进制即自动重试，不用改脚本。

### 5.2 compat 档（degraded 降级臂）—— 4 款 allowlist port 的前置

`--mode compat --allow-parse-failures`：现网在册 akumamaid 11 / erasqc 11 / erafgok 4 条
（eramaouex 已转 strict 无清单，历史档位曾走 compat）。
allowlist 按 `文件:行号` 匹配，§3.3 的失败面已是行级口径，接这个档只差「按清单降级为 THROW
空体桩 + manifest `degraded-slices` 段」。**另一路在做**；在它落地前，`--compiler auto` 见到
allowlist 在册就**直接走 Kotlin**（`③ allowlist 在册 ⇒ Rust 暂无 compat 档`），绝不用严格档
硬编一款本该降级的 port。

### 5.3 `--engine-report` 交接（整链 `compile→pack` 的最后一块）

`pack_release.py` 走 `--engine-config` 时必须能读到 erbcc 的引擎缺口报告 JSON（D11 必填，
候选路径 `build/engine-compat/engine-report.json` / `Kotera/tools/erbcc/build/engine-report.json`），
而这份报告现在**只有 Kotlin 侧 gradle 任务接线**（`tools/erbcc/build.gradle.kts:248` 把
`--engine-report` 传给 Kotlin CLI）。Rust CLI 没有这个开关 ⇒ Rust 编完后 pack 会判红（exit 3）。

`build_all.py` 的处置：Rust 腿编完后**当场做交接探测**（读 `erbcc --help` 的 usage 文本里有没有
`--engine-report`），没有就在同一次尝试里回退 Kotlin 重编，并把 `fallback_reason` 写进
`build-result.json`；同一批次后续 port 直接走 Kotlin（进程内备忘），不再重复这一次试探。
盘上若还躺着一份上一次 Kotlin 编译的 `engine-report.json`，**不算本次证据**（旧件不当真）。
探测是自动的：Kotera 一旦把 `--engine-report` 接进 Rust 腿，脚本一个字都不用改就切回 Rust。

### 5.4 `--foreign-corpus` 口径

第三方语料的 ERD / `_Rename.csv` 差异（Kotlin 侧 `CorpusCompile.kt:516` 一整条分支）。
待做。

### 5.5 语义对拍收口

eraTW 红线已全等；eraAV 代码面已全等，**只剩 `program.meta` 的装载期告警段**：
Rust 不产「重复函数定义」这类 `load-warn`（eraAV 实测 Kotlin 有 1 条、Rust 0 条，差 179 B）。
这是诊断面缺口，不影响 `.erbc`/`.stmt.idx` 与统计读数；要把第三方语料的「四件套逐字节等」
做实，这一步要么在 Rust 侧补告警产出，要么在验收口径里把 `load-warnings` 段明确豁免。
eraQueenA+ 5 个函数 / 25 条指令、eratohoymaem 153 条指令的历史差异同样按这条一起收。
**2026-12-13 补**：erafl（`em_ee_1824_v22`）与 eramaouex（`v24_1824`）的 meta 已含 `load-warnings`
归因行且与 Kotlin 逐字节等（见 §5.1 表格），说明这条缺口只落在还没被语句族/告警口径覆盖的语料上，
不再是「登记 8 款都带一段豁免」的全局口径。

## 6. 复现命令

```powershell
# 生产口径：批量出包（缺省 auto = 优先 Rust，失败/交接不了自动回退 Kotlin）
python batch\build_all.py --only eraav              # 看会走哪条腿：加 --dry-run
python batch\build_all.py --only eraav --dry-run    # 打印 compile 段真实命令（含 env）
python batch\build_all.py --only eraav --compiler rust     # 显式优先 Rust（仍会回退）
python batch\build_all.py --only akumamaid --compiler kotlin  # allowlist 款强制 Kotlin

# Rust 腿（带档位；数据目录放该语料的冻结排序键表；cwd 必须是 Kotera）
$env:ERBCC_RS_DATA_DIR='C:\tmp\erbcc-data-qa'
Kotera\tools\erbcc-rs\target\release\erbcc.exe compile `
  --corpus 'C:\game\eraQueenA+\ERB' --out C:\tmp\rust-qa `
  --engine-profile v24_1824

# 键表（一次生成，之后 build_all 自动缓存到 build/erbcc-rs-data/<sha16>/）
pwsh -File Kotera/tools/erbcc-rs/gen/dump-load-order.ps1 `
  -CorpusRoot 'C:\game\eraQueenA+\ERB' `
  -ErbccInstallDist Kotera/tools/erbcc/build/install/erbcc `
  -JdkHome C:\DSH\jdk17 -OutDir C:\tmp\erbcc-data-qa

# Kotlin 腿（EraPorter 生产口径）
Kotera\tools\erbcc\build\install\erbcc\bin\erbcc.bat compile `
  --corpus 'C:\game\eraQueenA+\ERB' --out C:\tmp\kotlin-qa `
  --mode strict --foreign-corpus --engine-profile v24_1824
```

未知档位的报错与 Kotlin 逐字同形（退出码 2）：

```
未知的 --engine-profile 档位: 'v25'（支持表:）
  snake_4981  （engine=snake  version=4.981）
  em_ee_1824_v22  （engine=em_ee  version=1824+v22+EMv18+EEv57）
  v24_1824  （engine=v24  version=1824+v24）
```

## 7. `batch/build_all.py` 的接线（2026-12-10）

### 7.1 开关与选腿

`--compiler {auto,rust,kotlin}`，缺省 `auto`。`auto` 走 **rust** 当且仅当四条同时成立
（判决唯一实现在 `plan_rust_leg()` 的 KDoc，dry-run 与真跑共用，不会漂移）：

1. **二进制在** `Kotera/tools/erbcc-rs/target/release/erbcc.exe`；
2. **键表目录可得** `build/erbcc-rs-data/<corpus 路径 sha256 前 16>/` 四件齐（hit 缓存；
   miss 就按 `gen/dump-load-order.ps1` 现场冻结，需要 `installDist` + `JAVA_HOME`）；
3. **allowlist 为空**（§5.2）；
4. **上次该语料没撞「未覆盖语句」闸**（`build/erbcc-rs-data/leg-cache.json`，条目绑
   `rust_exe_sha256`，换二进制自动作废）；没有缓存就试一次，撞闸即回退并记原因，本次不再试。

`--compiler rust` = 同样先试 Rust；`--compiler kotlin` = 不试。

### 7.2 回退语义（Rust 腿永不判红整链）

`compile_port()` 里所有 Rust 失败路径都会落到 Kotlin 腿：缺二进制 / 键表生成失败（缺
`installDist`、缺 JDK、缺 pwsh 都只记一行原因）/ allowlist 在册 / 闸失败 / 产物不全 /
§5.3 的 `engine-report` 交接缺口。日志里逐条 `[leg]`，`build-result.json` 里四条读数：

| 字段 | 含义 |
|---|---|
| `compiler_leg` | `rust` \| `kotlin`（**实际出产物的那条腿**） |
| `rust_exe_sha256` | Rust 二进制指纹（空 = 没试/没有二进制） |
| `compile_wall_ms` | 该腿墙钟（毫秒） |
| `fallback_reason` | 为什么回退（空 = 没回退） |
| `compile_legs` | 每次尝试的 `{leg, exit, wall_ms}`（含被放弃的那一跳） |

`out/<id>/compat.txt` 多一行 `编译腿: rust|kotlin（原因）`（有 compat.txt 的 port；
strict 无 payload 的 port 本来没有这份清单，读数落在 build-result.json 与 build.log 的 `[leg]` 行）。
既有字段与 `batch/validate_port.py` 的读法**未改动**。

### 7.3 验收读数（2026-12-10）

- `--dry-run --only eraav`：compile 段打印
  `...\release\erbcc.exe compile --corpus C:\game\eraAV\ERB --out ...\erbc-out --engine-profile v24_1824`，
  notes 里带 `env ERBCC_RS_DATA_DIR=...`、`cwd=...\Kotera`、交接提醒；
- `--dry-run --only akumamaid`：compile 段打印 gradle `compileCorpus ... -PcompileMode=compat -PallowParseFailures=...`，
  并注明 `编译腿：kotlin（③ allowlist 在册 ⇒ Rust 暂无 compat 档）`；
- 真实回退演练（桩驱动 `compile_port`）：① rust 编过但 `engine-report` 交接不了 ⇒ 回退 kotlin
  （`legs=[rust, kotlin]`）② 同批次第二款因备忘直接 kotlin ③ allowlist ⇒ kotlin
  ④ 撞闸 ⇒ `leg-cache.json` 记 `未覆盖语句`，下一轮 `auto` 直接 kotlin。

### 7.4 现网 15 款的选腿判决（`plan_rust_leg`，dry 口径不生成键表）

```
akumamaid        kotlin   ③ allowlist 在册 ⇒ Rust 暂无 compat 档
erafgok          kotlin   ③ allowlist 在册 ⇒ Rust 暂无 compat 档
erasqc           kotlin   ③ allowlist 在册 ⇒ Rust 暂无 compat 档
其余 12 款        rust     （eraav / eraawt / erafl / erainschool / erakancolle / eramaouex /
                           eramegaten / eraocg2 / eraqueenaplus / eratohoreverse /
                           eratohoymaem / rorona）
```

> **§7.4 的判决已被 §8 取代**：加上「对拍登记闸」后，`auto` 只放行**已登记且本次三件 sha 与登记值相等**的 port，未登记的一律回退 Kotlin（见 §8.1）。

## 8. 2026-12-11 收口：7 款登记在册 + eraFL 语句面清零

### 8.1 登记表（`batch/rust-parity.tsv`，准入判据 = 三件 sha 逐字节相等）

| port | 档位 | 编译腿 | 编译墙钟 | 四件套 | engine-report |
|---|---|---|---|---|---|
| eraav | v24_1824 | **rust** | 0.48 s | 1/1/1 | 相等 |
| eraawt | v24_1824 | **rust** | 0.95 s | 1/1/1 | 相等（5/5） |
| eramaouex | v24_1824 | **rust** | 1.97 s | 1/1/1 | 相等 |
| eraocg2 | em_ee_1824_v22 | **rust** | 7.57 s | 1/1/1 | 相等（5/5） |
| eraqueenaplus | v24_1824 | **rust** | 0.96 s | 1/1/1 | 相等 |
| eratohoreverse | v24_1824 | **rust** | 1.36 s | 1/1/1 | 差 1 行（Kotlin 侧把裸指令 `OUTPUTLOG` 误报为 unknownFunction，属已知不闭合面） |
| eratohoymaem | em_ee_1824_v22 | **rust** | 5.59 s | 1/1/1 | 相等 |
| 其余 8 款 | — | kotlin | 42–112 s | — | — |

全量 15 包重出 **2 265 s**（全部走 Kotlin 时 3 377 s，−33%）。

### 8.2 eraFL：未支持语句 **3 272 → 0**，但产物仍差 8 个函数

- `VARI`/`VARS` **定义级私有变量腿**已接（装载相位预扫描 + 行内登记 + `VAR_DECL` 发射，对齐 `CorpusScan.kt:258-276`）；`parseFailures 0`、13,313/13,313 unit 全发射、函数表 13,313 条名字逐一相同。
- 仍差 **−74 条指令 / 8 个函数**，根因全部**不在 erbcc-rs 内**：
  - **A（+32 条）**：内建方法的 `evalRef` 没有数据面 —— `XML_GET`/`XML_GET_BYNAME`（`XmlMethods.kt:82` 的 `intRef`）、`DT_ROW_ADD`（`MapDataTableMethods.kt:181`）等声明了 `evalRef`，Rust 靠手抄名单判不出来。**修法：从活注册面导出 TSV**（照 `dump-builtins` 的既有做法），不许再加名字。
  - **B（−106 条）**：`dump-funcodes` 的 `var` 段缺**常量值**列，缺省实参补位折不了 `#DIM CONST` 名字（`カラー_ピンク` → 189）。
  - **C/D（字节差）**：`{}` 续行块的行号口径（Rust 取 `{` 行、Kotlin 取闭合 `}` 行）、`KOJO_DEFINE_K5001_IS_MASTER_KOJO` 的行归属。
- 结论：eraFL **继续走 Kotlin 腿**，对拍未全等就不登记（宁慢不歪）。

### 8.3 两条踩过的坑（对拍必读）

1. **meta-scan 缓存键不含二进制 digest**：`%TEMP%\erbcc-corpus-cache\<root-sha16>\meta-scan\<key>.bin` 的键只看词法器配置 + 宏表 + 重命名表 + 文件 sha。改了编译器却不换键 ⇒ 读到陈旧 meta（实测表现：`function` 行 `argInt 0 0`、`signature SIG1|ret:U`）。**对拍一律 `ERBCC_META_SCAN_CACHE=0`（必要时连 `ERBCC_PARSE_CACHE=0`）**，或把 exe digest 并进缓存键。
2. **Rust 腿产物缺 `corpus-patches-digest` 行**：Kotlin 腿由 gradle doLast 追、Rust 腿没有 ⇒ 出包新鲜度闸判红（`manifest 没有 corpus-patches-digest 行（旧编译器产物）`）。已由 `batch/build_all.py::append_corpus_patch_digest` 补上（直接复用 `Kotera/devtools/rustcc_entry.py` 的 `patch_assets_digest`，不抄第二份）。

### 8.4 剩余（下一棒）

1. eraFL A/B 数据面（导出 `evalRef` 列、常量值列）→ 收全等 → 登记；
2. eraFL C/D 行号口径；
3. Rorona：raw 语料两侧同拒（`LOCALS '= %UNICODE(0x2717)%`），要走 `games.tsv` 记的声明式补丁 staging 才对拍；
4. `family-cmp` 的两个测量工具缺口（`ArgBody::Call` 比较臂、同名标签重复定义的配对口径）—— 只影响诊断工具，不影响产品产物；
5. 4 款 allowlist port（akumamaid / erafgok / erasqc …）：Rust 暂无 compat 档，仍走 Kotlin。

## 9. 红线闸：一条命令验「Rust 腿仍等于基线」

```powershell
# 必须从 Kotera 仓根语义下跑（compiler-digest 要仓内源码标记）；先关掉其它 JVM 腾内存
python batch\redline_check.py                # 用 Kotera/tools/erbcc-rs/target/release/erbcc.exe
python batch\redline_check.py --exe <path> --keep   # 换二进制 / 保留产物排障
```

- 基线数据：`batch/redline-expected.json`（语料根、档位 `snake_4981`、三件 sha256 与字节数）；
- 三个缓存强制关（`ERBCC_META_SCAN_CACHE` / `ERBCC_PARSE_CACHE` / `ERBCC_DIM_CTX_CACHE`），否则会读到陈旧 meta；
- 为什么必须固化：红线被改坏过两次，其中一次 lane 自报「不可复现」；实测排除干扰后发现是它自己的改动改变了 eraTW 产物。**任何 erbcc-rs 改动在交给组长前都要跑这条闸**，红了就不许交。
- 内存：eraTW 全量峰值约 9 GB，先 `Get-Process java | Stop-Process`，必要时重试 2–3 次（OOM 会以 `memory allocation of N bytes failed` 退出）。
- **「复验登记」与「复验两腿仍等」是两条命令**：`gates.py` 里的 `parity_audit` 只拿**当前**
  `erbcc.exe` 重编 Rust 腿、比登记 sha —— 它证明的是「Rust 侧没漂」，**证明不了**「与 Kotlin
  腿仍逐字节等」。后者用 2026-12-13 新增的 `--dual`（同语料再跑一遍 Kotlin 腿，
  `erbc / meta / stmt.idx / manifest` 四件互比；要 `JAVA_HOME` + `:tools:erbcc:installDist`）：

```powershell
$env:JAVA_HOME='C:\DSH\jdk17'
python batch\parity_audit.py --only erafl,eramaouex --dual    # 只验这两款
python batch\parity_audit.py --dual                            # 全部登记行（staging 仍默认 SKIP）
```

## 10. compat 档（degraded 降级臂）：侦察结论 —— **暂不做**，但闸已松开

`akumamaid` / `erafgok` / `erasqc` / `eramegaten` 只能走 Kotlin 腿，唯一原因是 Rust 侧没有 compat 档。2026-12-11 做了只读侦察（逐条 `文件:行号` 取证），结论：**现在不值得做**。

### 10.1 Kotlin compat 档的精确语义（要做到逐字节相等必须照抄的部分）

- **清单粒度** = `相对路径:0基行号`，比对的是**失败条目集合**（`Main.kt:715-750`）；清单外失败或清单未命中都 exit 1，后者再分「源文件不在语料根 / 行号漂移」两桶。
- **降级粒度 = unit（切片）级**：一条失败行毒化整切片，并额外记一条切片头失败；unit 全集来自符号表（`CorpusCompile.kt:1041-1068`），所以降级函数**保留函数名与 meta 行**。
- **桩形态**：`degradedBody` = 单条 `THROW "调用了一个加载时解析失败的函数"`（`LangKey.CalledFailedFunc.renderZhs()`），发射时再补合成 `RESULT = 0` marker 与 `_RET` ⇒ 实体 2 条指令、语句池 2 条 marker（`CorpusCompile.kt:1293-1316`、`ErbProgramCompiler.kt:500-522`）。
- **不适用桩的情形**：PLUGIN-POLICY 禁载标签走「无条件空体」，不吃 `degradedStub`（`CorpusCompile.kt:1442-1451`）。
- **manifest**：`degraded-slices <N>` + `degraded <file>:<line> <message>`，按 (file,line,message) 排序、CR/LF 归一；空段整段省略（`ErbcArtifacts.kt:336-343`）。`validate_port` inv4 就吃这一段（`batch/validate_port.py:405-508`）。

### 10.2 为什么不做

1. **风险压在信任基座上**：Rust 的严格档判决与覆盖闸是全项目唯一被「红线 + 8 款登记」钉住的可信面。接 compat 档要动 `strict_parse_fail_precheck`（`rustcompile.rs:1220-1247`）与 `fail_closed_on_uncovered`（`:1249-1298`），而 `note_parse_failure` 复用了 `note_unsupported`（`family.rs:2734-2739`）—— 图省事跳过覆盖闸就会把**真·未覆盖语句**一起放过，正是 §5.1 花整轮修掉的静默丢语句缺陷。
2. **买到的只是速度**：4/15 款 port 每次编译省约 10 s，产出仍是「含死函数的降级包」。
3. **清单在持续缩小**（治理方向是上游修掉而不是登记降级）。
4. **`eramegaten` 不属于这一类且最难**：它的 5 条是 `ArgSubscriptOnlyConst`（标签行形参下标必须编译期常量），Rust 的 `parse_label_param_names` 对 `@F, (A)+1` 是**静默丢位**、连失败都不产生（`rustcompile.rs:1675-1680` 的 TODO(verify)）；接它要先移植「标签行形参拒绝」语义，而且条目数随引擎档变（13→9→5）。

### 10.3 已经做了的低成本收敛

- 选腿规则 ③ 从「Python 里写死」改成**能力探测** `rust_supports_compat()`（读 `erbcc --help` 有没有 `--allow-parse-failures`，一次/进程缓存，与 `rust_supports_engine_report` 同形）。今天行为完全不变；将来 Rust 真接上时 **build_all 一行不用改**，也不会再出现「编译器侧已支持、Python 侧仍回退」的漂移。
- 回退原因文案改成可诊断的整句（含「降级臂未接」与文档指向）。

### 10.4 若将来要做：分三步，别一口气上

1. **M0（可先合入，行为不变）**：CLI 面（`--mode` / `--allow-parse-failures` 进 `CompileArgs`）、清单解析与集合校验、`ManifestExtras.degraded` 接线（`rustcompile.rs:1065-1070` 现在是硬编码空表）、`cli.rs` / `usage-subset.tsv` / `cli_contract.rs` 三处契约同步、`rustcc_entry.py:1011-1016` 的放行。此档在「清单集合不等」处仍 fail-closed，接口先就位。
2. **先单独合入覆盖闸的 carve-out**（独立计数器，只抵解析失败那一份，只对清单命中的 unit 生效），**不带 compat 语义**，用红线闸证明零漂移。
3. **M1**：只支持「函数体内行级解析失败 ⇒ 整切片 THROW 桩」这一类的桩发射（`rustcompile.rs:467-494` 分流 + 照 `family.rs:7391-7430` 的手搓桩范式），并用「单函数夹具级」逐字节对拍把桩的七处形态（marker 串、`RESULT = 0`、`_RET`、`slot_count`、`param_names=[]`、`labels=[]`、行号）一次钉死，再上真实 port。

### 10.5 判据（真做时）

- **闸 A**：同一 staging 语料 + 同一份 allowlist 双跑，比 `program.erbc` / `program.meta` / `program.stmt.idx` 三件逐字节（登记进 `batch/rust-parity.tsv`）。
- **闸 B**：`degraded` 条目集合双向互差为空且计数相等（manifest 不参与 parity 三件，靠 inv4 + 一条 build 期前置对账）。
- **闸 C**：`python batch\redline_check.py` PASS + 8 款登记值不变。
- **不能承诺**：`manifest.txt` 全文逐字节（降级消息文案是两套前端各自拼的）；口径要么白名单「文案列不比」，要么对齐文案（成本陡增）。

### 9.1 登记表审计：`batch/parity_audit.py`

红线闸管「主语料」，这条管「8 款登记仍然成立」——登记闸只在**出包时**生效，平时改了编译器没出包，登记表可能已经悄悄失效。

```powershell
python batch\parity_audit.py                    # 全部登记行
python batch\parity_audit.py --only erafl --keep # 单款 + 保留产物
```

- 语料根取 `batch/games.tsv` 的 `game_root`（相对路径按 `--game-root-base`，缺省 `C:\game`，与出包同一个常量 `build_all.DEFAULT_GAME_ROOT_BASE`）；
- 键表走 `build_all.ensure_rust_keytable`（与出包同一条路径），三个缓存强制关；
- 登记行备注里注明需 staging 的 port 默认 SKIP（`--include-staging` 才跑）；
- **一处审计都没跑成会返回 2 而不是 0**（避免「全 SKIP 却报 PASS」的假绿）。

2026-12-11 首跑读数：`eraav / eraqueenaplus / eramaouex / eraawt / eraocg2 / eratohoreverse / erafl` **7/7 OK**（`eratohoymaem` 因需 staging 跳过）。

### 9.2 一条命令跑完四条闸：`batch/gates.py`

```powershell
python batch\gates.py                  # 1 manifest + 2 登记审计 + 3 红线（实测 ~39 s）
python batch\gates.py --fast           # 只跑 manifest 自洽（~2 s）
python batch\gates.py --with-validate  # 再加 15 款声明闸（最贵）
```

顺序刻意按「便宜的先跑」排，任一步红立刻停：`manifest --check`（2 s）→ `parity_audit`（12 s）→ `redline_check`（25 s，峰值 9 GB）→ `validate_port --all`（默认关）。

**任何 erbcc-rs 改动的交付前动作就是这一条**（而不是各自记着跑哪几条）。2026-12-11 首跑：三步全 PASS，累计 38.5 s。

### 9.3 二进制新鲜度：选腿 ① 的第五个条件（2026-12-13）

`plan_rust_leg` 原先只问「erbcc.exe 在不在」，于是**升子模块 pin 后忘记 `cargo build` 会静默用旧编译器**：`git checkout`
把 `Kotera/**/*.rs` 的 mtime 刷成当前时间，exe 还是上一版，产物、对拍、红线全拿同一个旧 exe 比 —— 三个闸都查不出来。

现在的判据与动作：

- **判据**：`Kotera/` 下任何 `*.rs` / `*.toml`（跳 `target`/`build`/`.git`）的**最新 mtime 比 exe 新 2 s 以上**即「陈旧」；
  与 cargo 自己的重编判定同源，切回旧分支那种「内容同、时间新」只会触发一次空转（cargo 秒回 `Finished`）。
- **真跑**（`probe_keytable=True`）：先 `cargo build --release --offline`（cwd `Kotera/tools/erbcc-rs`，900 s 上限），成功即按
  新 sha 继续走 rust；失败记 **①b** 阻断并回退 Kotlin（fail-closed：宁可用慢腿，不拿旧编译器出包）。
- **`--no-rust-rebuild`**：关掉自动重编，陈旧就直接 ①b 回退 Kotlin（CI/断电风险环境用）。
- **dry-run**：不编不写盘，只在 notes 里写「真跑会先重编」。

```powershell
# 只看当前一句话读数（会扫一遍 Kotera 源码树，100 出头个文件，毫秒级）
python -c "import sys;sys.path.insert(0,'batch');import build_all as b;from pathlib import Path;print(b.rust_exe_stale(Path('.').resolve(), b.rust_exe(Path('.').resolve())))"
```

2026-12-13 实测：`touch Kotera/tools/erbcc-rs/src/main.rs` ⇒ 报「陈旧 1 分钟」；真跑口径自动重编 9.0 s 后 stale=False；
`--no-rust-rebuild` 下三档全部 `腿=kotlin` 且理由为 ①b。
