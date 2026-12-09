# Rust 编译链（erbcc-rs）在 EraPorter 上的现状

> 结论先行：**可以用，但还不能换链**。速度 2.5x–6x，产物与 Kotlin 腿尚未逐字节相等。
> 2026-12-09 已补：两个「第三方语料根本跑不起来」的硬缺口（Kotera `b2d7d79`）、
> `--engine-profile` 三档门控、以及「解析失败不再静默吞掉」的严格档判决。

## 1. 上游是什么状态

- Kotera `tools/erbcc-rs` 是完整的 Rust 编译器（含 `incremental.rs` 内容寻址增量、mimalloc）。
- `Kotera/devtools/rustcc_entry.py` 是上游默认编译入口（R9-F 起默认链不起 JVM，
  `--legacy-kotlin` 是应急/对拍档）。
- Rust CLI 是 Kotlin CLI 的**声明式子集**（见 `tools/erbcc-rs/src/cli.rs` 头注与
  `tests/data/rust-scan/usage-subset.tsv`）：`--mode compat` + `--allow-parse-failures`
  仍缺；`--engine-profile` 已补（见 §3）。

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

## 4. 实测（本机 Windows / cargo release / 2026-12-09）

| 用例 | Kotlin 腿 | Rust 腿 | 结论 |
|---|---|---|---|
| eraQueenA+，无档位 | — | 19,876,588 B / `b8e95fd4…` | 基线 |
| eraQueenA+，`--engine-profile v24_1824` | 26.1 s | 4.2 s | **与无档位逐字节相同** ⇒ 门控对干净语料是空操作 |
| eratohoymaem（staging，em_ee），`em_ee_1824_v22` | 79.7 s / 1,194,229 指令 / 111,999,063 B | 20 s / 1,194,076 指令 / 111,993,578 B | 都能编过；差 153 条指令 / 5,485 B（语义面） |
| eratohoymaem（staging），`v24_1824` | exit 1，失败面 = `IMAGE.ERB:261/286`、`TITLE.ERB:184`（0 基） | exit 1，**同样三行**（`262/287/185` 1 基） | **失败面逐行相同** |
| eraAkumaMaid（staging，含 junction，无档位） | 62.9 s | **25.5 s** | 2.5x |

## 5. 换链还差什么（按优先级）

1. **`--mode compat --allow-parse-failures`**：EraPorter 有 4 款靠 degraded allowlist 出包
   （akumamaid 11 / erasqc 11 / erafgok 4 / eramaouex 若干）。allowlist 按 `文件:行号` 匹配，
   §3.3 的失败面已是行级口径，接这个档只差「按清单降级为 THROW 空体桩 + manifest
   `degraded-slices` 段」。
2. **0 参空体桩腿**（`CorpusCompile.kt:1468-1480`）：它同时是「函数面按档位收口」的前提
   —— 见 §3.4。
3. **`--foreign-corpus`**：第三方语料的 ERD/rename 口径。
4. **语义对拍收口**：eraQueenA+ 5 个函数 / 25 条指令、eratohoymaem 153 条指令的差异钉到 0，
   才能谈「产物逐字节相同」这条换链红线。

## 6. 复现命令

```powershell
# Rust 腿（带档位；数据目录放该语料的冻结排序键表）
$env:ERBCC_RS_DATA_DIR='C:\tmp\erbcc-data-qa'
Kotera\tools\erbcc-rs\target\release\erbcc.exe compile `
  --corpus 'C:\game\eraQueenA+\ERB' --out C:\tmp\rust-qa `
  --engine-profile v24_1824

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
