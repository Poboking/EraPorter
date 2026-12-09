# Rust 编译链（erbcc-rs）在 EraPorter 上的现状

> 结论先行：**可以用，但还不能换链**。速度约 6x，产物与 Kotlin 腿尚未逐字节相等。
> 2026-12-09 已补掉两个「第三方语料根本跑不起来」的硬缺口（Kotera `b2d7d79`）。

## 1. 上游是什么状态

- Kotera `tools/erbcc-rs` 是完整的 Rust 编译器（含 `incremental.rs` 内容寻址增量、mimalloc）。
- `Kotera/devtools/rustcc_entry.py` 是上游默认编译入口（R9-F 起默认链不起 JVM，
  `--legacy-kotlin` 是应急/对拍档）。
- 但 Rust CLI 是 Kotlin CLI 的**声明式子集**（见 `tools/erbcc-rs/src/cli.rs` 头注）：
  没有 `--engine-profile`、没有 `--foreign-corpus`、没有 `--mode compat`
  + `--allow-parse-failures`。

## 2. 2026-12-09 补的两个缺口（Kotera `b2d7d79`）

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

## 3. 实测（本机 Windows / cargo release / 2026-12-09）

| 语料 | 文件 | Kotlin 腿 | Rust 腿 | 倍数 | 产物一致性 |
|---|---|---|---|---|---|
| eraAkumaMaid（staging，含 junction） | 869 | 62.9 s | **25.5 s** | 2.5x | 不同（Kotlin 走 compat 容错档，Rust 无此档） |
| eraQueenA+（原语料，strict v24） | 525 | 26.1 s | **4.2 s** | **6.2x** | **不相等**：函数 2814 vs 2819、指令 308232 vs 308257、`program.erbc` 19,876,588 vs 19,878,657 B |

eraQueenA+ 的差异是**纯语义面**（条数与函数个数），不是压缩/序列化差异 ——
说明 Rust 前端与 Kotlin 前端在同一严格档下仍有少量分叉。

## 4. 换链还差什么（按优先级）

1. **`--engine-profile`**：EraPorter 15 款全靠 Engine Profile 选档（`v24_1824` /
   `em_ee_1824_v22` / `snake_4981`，含命令面、函数面、保留名三张能力表）。
   Rust 侧 0 处 profile 概念（`grep profile src/*.rs` 无命中），等于只实现了一个方言。
2. **`--foreign-corpus`**：第三方语料的 ERD/rename 面口径。
3. **`--mode compat --allow-parse-failures`**：EraPorter 有 4 款靠 degraded allowlist 出包
   （akumamaid 11 / erasqc 11 / erafgok 4 / eramaouex 若干）。
4. **语义对拍收口**：把上面 eraQueenA+ 那 5 个函数 / 28 条指令的差异钉到 0，
   才能谈「产物逐字节相同」这条换链红线。

## 5. 什么时候值得回去做

- 单次全量重出的收益：14 款 ×（62.9-25.5）≈ 9 分钟；小语料款（525 文件）能到 6x。
- 但拿不到「产物等价」之前，换链等于把 14 个已验收的包换成未对拍的新产物 —— 不建议。

## 6. 复现命令

```powershell
# Rust 腿（strict 单档，无 profile 语义）
$env:ERBCC_RS_DATA_DIR='C:\tmp\erbcc-data-qa'
Kotera\tools\erbcc-rs\target\release\erbcc.exe compile `
  --corpus 'C:\game\eraQueenA+\ERB' --out C:\tmp\rust-qa

# Kotlin 腿（EraPorter 生产口径）
Kotera\tools\erbcc\build\install\erbcc\bin\erbcc.bat compile `
  --corpus 'C:\game\eraQueenA+\ERB' --out C:\tmp\kotlin-qa `
  --mode strict --foreign-corpus --engine-profile v24_1824
```
