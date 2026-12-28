<div align="center">

<img src="assets/logo.svg" width="120" alt="EraPorter" />

# EraPorter

**把 era 游戏一键打包成安卓 APK 包。**

<sub>18 款在册 · 独立包名 · 同机共存 · 不跑模拟器 · 工程上是 eratw-pocket 的冻结 fork（批量打包工具 + 每游戏 profile）</sub>

简体中文 · [English](README_EN.md) · [日本語](README_JA.md)

<p>
<a href="https://github.com/Poboking/EraPorter/releases/latest"><img alt="release" src="https://img.shields.io/github/v/release/Poboking/EraPorter?style=for-the-badge&label=release&labelColor=6E4BFF&color=1FD3E6"></a>
<a href="#成品包玩家直接下这份"><img alt="18 APKs" src="https://img.shields.io/badge/APKs-18-3B7DFF?style=for-the-badge"></a>
<a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-6E4BFF?style=for-the-badge"></a>
</p>

<p>
<img alt="Android 5.0+ / API 21" src="https://img.shields.io/badge/Android_5.0%2B-API_21-3DDC84?style=flat-square&logo=android&logoColor=white">
<a href="https://github.com/Poboking/Kotera"><img alt="engine: Kotera (MIT)" src="https://img.shields.io/badge/engine-Kotera_%C2%B7_MIT-8B5CF6?style=flat-square"></a>
<img alt="Kotlin 2.0.20" src="https://img.shields.io/badge/Kotlin-2.0.20-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
<img alt="Jetpack Compose" src="https://img.shields.io/badge/UI-Jetpack_Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white">
</p>

<p>
<img alt="Rust leg parity 8/18" src="https://img.shields.io/badge/Rust_parity-8%2F18-DEA584?style=flat-square&logo=rust&logoColor=black">
<img alt="gates 4/4 PASS" src="https://img.shields.io/badge/gates-4%2F4_PASS-brightgreen?style=flat-square">
<img alt="smoke 18/18 PASS" src="https://img.shields.io/badge/smoke-18%2F18_PASS-success?style=flat-square">
<img alt="last commit" src="https://img.shields.io/github/last-commit/Poboking/EraPorter?style=flat-square&color=8B5CF6">
</p>

<p>
<img alt="status: frozen" src="https://img.shields.io/badge/status-frozen-9CA3AF?style=flat-square">
<img alt="no emulator required" src="https://img.shields.io/badge/no_emulator-required-FF69B4?style=flat-square">
<img alt="no telemetry" src="https://img.shields.io/badge/telemetry-none-11A97A?style=flat-square">
<img alt="made with coffee + ERB" src="https://img.shields.io/badge/made_with-%E2%98%95_%2B_ERB-6F4E37?style=flat-square">
</p>

</div>

本仓把 [eratw-pocket](https://github.com/Poboking/eratw-pocket) 的安卓壳层（Compose UI / 资源解包 / 存档 / 音频 / 设置）
与引擎仓 [Kotera](https://github.com/Poboking/Kotera)（以 `Kotera/` 子模块检出）组合起来，并新增
`batch/` + `ports/`，用来把多款 era 游戏批量打成**各自独立包名**的 APK。

> 这是**一次性冻结项目**：不追上游、不长期维护。冻结说明见 [FROZEN.md](FROZEN.md)。

## 这是什么

- 只做壳层：游戏语义全部交给 Kotera 引擎（两个仓之间没有语义耦合）。
- 每款游戏一套出包身份：`ports/<id>/profile.json`（游戏名 / app 显示名 / 包名 / 加载页文案 / 教程模式）
  与 `ports/<id>/engine.config.json`（引擎档：`v24_1824` / `em_ee_1824_v22` / `snake_4981`）。
- 一键批量：`python batch/build_all.py` 读 `batch/games.tsv`，逐游戏「清 erbc → 编语料 → 出 APK → 归档」，
  编译/出包失败时按 `engine_try` 顺序**自动回退引擎档**。

## EraPorter Studio（自己出包，Windows 一键）

不想等别人出包？把自己在玩的 era 游戏拖进 Studio，点两下就得到一个能装的 APK。

- **一个 exe 就够**（约 73 MB）：骨架 APK、签名证书、精简 JRE、ERB 编译器全部内置，
  不用装 JDK / Android SDK / Gradle，全程不联网。
- 拖游戏文件夹或 `.zip` → 自动认游戏根、数脚本、估体积 → 填应用名（包名自动跟着变）→ 开始打包。
- 走的是本仓同一套壳层与引擎；签名证书固定，**跨机器可原地覆盖升级**。
- 下载：<https://github.com/Poboking/EraPorter/releases/latest>

> 语料在 **strict 档**编译：脚本有解析错误就不出包（宁可不给，也不给错包）。
> 只认源码不认成品：`ERB/` 里的 `.erb` 会被编成 `erbc.v1`，`CSV / resources / sound / plugins`
> 按壳层自己的口径随包，`emuera.config` 原样带走。

## 成品包（玩家直接下这份）

**最新发布：** https://github.com/Poboking/EraPorter/releases/latest

18 款游戏，**各自独立包名**（可同时装在同一台手机上，互不覆盖）。每个包都已单独打过一遍模拟器首事件冒烟：装得上、冷启动、进得了正片、能推进、无脚本红字、被测进程无 FATAL。

> 下表随 `MANIFEST.tsv` 同步（`python batch/manifest.py` 生成，数字以清单为准）；每包均过模拟器首事件冒烟。

| 游戏 | 包名 | 引擎档 | 体积 | 版本 |
|---|---|---|---|---|
| eraAkumaMaid | `com.eraporter.akumamaid` | v24_1824 | 107.5 MiB | 1.0.8+9 |
| eraAV | `com.eraporter.eraav` | v24_1824 | 40.3 MiB | 1.0.6+7 |
| eraAWT | `com.eraporter.eraawt` | v24_1824 | 45.2 MiB | 1.0.4+5 |
| eraFGOK | `com.eraporter.erafgok` | v24_1824 | 78.8 MiB | 1.0.3+4 |
| eraFL | `com.eraporter.erafl` | em_ee_1824_v22 | 61.7 MiB | 1.0.9+10 |
| eraInSchool | `com.eraporter.erainschool` | v24_1824 | 49.7 MiB | 1.0.3+4 |
| eraKanColle | `com.eraporter.erakancolle` | v24_1824 | 75.1 MiB | 1.0.4+5 |
| eraMaouEx | `com.eraporter.eramaouex` | v24_1824 | 42.3 MiB | 1.0.4+5 |
| eraMegaten | `com.eraporter.eramegaten` | em_ee_1824_v22 | 220.8 MiB | 1.0.2+3 |
| eraOCG2 | `com.eraporter.eraocg2` | em_ee_1824_v22 | 194.3 MiB | 1.0.3+4 |
| eraQueenA+人外扩展版 | `com.eraporter.eraqueena` | v24_1824 | 44.1 MiB | 1.0.11+12 |
| eraSQC | `com.eraporter.erasqc` | em_ee_1824_v22 | 165.8 MiB | 1.0.3+4 |
| eratk魔改版12.21 v2 | `com.eraporter.eratk` | em_ee_1824_v22 | 297.2 MiB | 1.0.12+13 |
| eratohoReverse | `com.eraporter.eratohoreverse` | v24_1824 | 45.8 MiB | 1.0.9+10 |
| eratohoYMAEM | `com.eraporter.eratohoymaem` | em_ee_1824_v22 | 71.6 MiB | 1.0.2+3 |
| eratw魔王改版 | `com.eraporter.eratwmaou` | snake_4981 | 725.6 MiB | 1.0.0+1 |
| eratw画蛇添足版4.980 | `com.eraporter.eratwt4` | snake_4981 | 474.6 MiB | 1.0.0+1 |
| Rorona | `com.eraporter.rorona` | em_ee_1824_v22 | 198.7 MiB | 1.0.3+4 |

> 另有 1 个在册端口 `eratohoreverse-r9a`（`games.tsv` PASS，未进本批 `MANIFEST.tsv`）以及各端口补层/补丁/降级完整明细，见 [逐游戏实测兼容矩阵](docs/compatibility.md)。

### 怎么装

1. 手机允许「安装未知应用」后点装即可；**minSdk 21（Android 5.0+）**，ABI `arm64-v8a` / `armeabi-v7a`。
2. 首次启动会把随包数据解到应用私有目录（大包 10–60 s，eraMegaten / eraOCG2 / eraSQC 更久），之后从标题进游戏。
3. 18 个包可并存；同一个包名的新版本直接覆盖升级。

### 怎么校验（可选但推荐）

- Release 里带 `MANIFEST.tsv`：每包的 `sha256` / 字节数 / 版本 / 包名 / 引擎档；
- 逐包核对 `sha256`（PowerShell：`Get-FileHash <apk> -Algorithm SHA256`）；
- 签名统一为发布证书 `CN=eratw-android-port`（`apksigner verify --print-certs`）。

### 已知限制

- **eraMegaten**：原版即拒的 5 个函数（`ArgSubscriptOnlyConst`）按降级清单变成「调用即报错」的桩，正常玩法路径不经过。
- 目前全部读数来自 Android 模拟器（AVD `eratw_api34`，x86_64 + `libndk_translation`）与桌面 vmdbg；**真机机型差异尚未覆盖**，遇到问题请附机型 + 日志。
- 编译腿：18 款里有 8 款走本仓自研的 Rust 编译器（产物与 Kotlin 腿**逐字节相同**才允许），其余走 Kotlin 腿；这条对玩家无感，只影响出包速度。

---

## 准备

1. **Windows 10/11 x64**，磁盘至少留 20 GiB（每款完整包数百 MiB）。
2. **JDK 17**（Temurin 17）：设 `JAVA_HOME`。脚本找不到时也会尝试 `C:\DSH\jdk17`。
3. **Android SDK**（platforms + build-tools）：设 `ANDROID_HOME`，或在仓根 `local.properties` 写
   `sdk.dir=<SDK 路径>`。
4. **Python 3.10+** 与 `pip install pyyaml`（`devtools/pack_release.py` 读引擎/语料身份表要用）。
5. **Kotera 子模块**：`git submodule update --init --recursive`（仓内 `Kotera/` 必须有内容）。
6. **游戏数据自备**：把游戏根放到 `C:\game\<目录名>`（目录名与 `batch/games.tsv` 的 `game_root` 对应；
   eraMegaten 的数据面在 `eraMegaten/data`，清单里已写相对路径）。**公开仓不含任何游戏数据。**

## 一键出包

```bat
python batch/build_all.py                     :: 全量（按 games.tsv 串行）
python batch/build_all.py --only eraav,rorona :: 只出几款
python batch/build_all.py --resume            :: 断点续跑（跳过已 PASS）
python batch/build_all.py --dry-run           :: 只打印编译/出包命令，不构建
python batch/build_all.py --doctor            :: 环境体检（工具链/子模块/游戏根/profile/出包脚本）
```

单款只读体检（不编译、不写盘）：

```bat
python batch/scan_game.py C:\game\eraAV
```

## 产物在哪

```
out/<id>/
  <游戏名>-<版本>+<versionCode>-<git7>-<full|noassets>-<sha8>.apk   ← 归档 APK
  ...apk.sha256.txt                                                  ← sha256
  build.log                                                          ← 全程日志
  attempt-<n>-<引擎档>.log                                           ← 每个引擎档单独日志
  engine.config.<引擎档>.json                                        ← 本档实际用的引擎配置
  build-result.json                                                  ← 机器可读结果（状态/原因/档位/sha）
out/MANIFEST.tsv                                                    ← 全部产物总清单
batch/logs/<id>.log                                                 ← 日志副拷贝（gitignore）
```

`python batch/manifest.py` 只纳入 `batch/games.tsv` 登记的游戏（`out/e2e`、`out/erbc`、`out/erbc_rescue`
等非游戏目录不进清单）；旧包没有 `build-result.json` 时从归档 APK 名 + games.tsv/ports 记录回填
版本/引擎档，回填不出直接报错退出。`python batch/manifest.py --check` 额外核对清单里的
sha256/字节数与实物是否一致、PASS 行是否都有 APK（不通过退出 1）。

## 引擎档（三选一，失败按 engine_try 顺序回退）

| 档位 | engine.config.json | 适用 |
|---|---|---|
| `v24_1824` | `{"schema":1,"engine":"v24","version":"1824+v24"}` | vanilla Emuera 1.824 系列（1.824+vN / 1.824cn；不含所谓 Eremuera 引擎族——该标签系探针误报） |
| `em_ee_1824_v22` | `{"schema":1,"engine":"em_ee","version":"1824+v22+EMv18+EEv57"}` | EM+EE 系列（exe 名含 `+EM`+`+EE`，如 eraSQC） |
| `snake_4981` | `{"schema":1,"engine":"snake","version":"4.981"}` | eraTW 4.981 / Skia 系列（第三方游戏最后兜底） |

### 兼容矩阵（档位 × 已取证方言分歧）

| 运行期行为 | `v24_1824` | `em_ee_1824_v22` | `snake_4981`（缺省） |
|---|---|---|---|
| 字符串 `>=`/`<=` | 退化为 `<` | 修复 | 修复 |
| `GETNUM(NICKNAME/MASTERNAME, …)` | 可查 | 仅 `NAME`/`CALLNAME`，余者得 `-1` | 仅 `NAME`/`CALLNAME`，余者得 `-1` |
| `RELATION:1:"主人称呼"` 逆引 | 可解析 | 可解析 | 不可解析 |
| 在用游戏数 | 9 | 7 | 2 |

三 facet 的取值集合与 C# 出处见 `Kotera/core-vm/src/main/kotlin/com/eratw/port/core/proc/RuntimeCompatibilityProfile.kt:126-130`；
档位能力表（函数面 / 行首命令）见 `Kotera/core-vm/.../compat/EngineProfileData.kt` 的 `SNAKE_*` / `EM_EE_*` / `V24_*`。
每游戏的降级切片数、补丁数、ERB 补层与发布清单归属详表见 **[docs/compatibility.md](docs/compatibility.md)**（由 `python batch/gen_compatibility_doc.py` 自动生成，唯一口径）。

`batch/games.tsv` 每行的 `engine_try` 是逗号分隔的回退顺序；`status` 由 build_all 回写 PASS/FAIL，
失败原因写在 `notes` 的 `run …` 段。

## 已知问题 / 风险

- 本仓是「app 仓 + Kotera 子模块」布局，而部分 `devtools/` 脚本按旧单仓路径找 `specs/`。
  `batch/build_all.py` 出包期间会临时把 `<仓根>/specs` 接到 `Kotera/specs`，结束即摘除（不落常驻文件）；
  若 `specs/` 已由人放好则原样使用。出包脚本真被修好后此桥自动变成无害冗余。
- 默认 `--offline --no-update --allow-debug-sign`：**不上报、不内置更新源**；`--allow-debug-sign` 只是出包脚本的参数名，**不等于用 debug 证书签名**——在册 18 包实测签名证书为发布证书 `CN=eratw-android-port, OU=release, O=eratw-port, C=CN`（`apksigner verify --print-certs` 读数，SHA-256 `e2fad8c6342ca97a…`），仍只适合内测分发。
- 出包期间**不要同机并行其它 Gradle 构建**（会互相拖慢数倍）。
- 游戏根里的 `.git` / 存档 / 多余文件会被一并考虑进随包资源，发行前建议用干净的玩家树。
- 签名/版本：第三方包版本线各自从 `1.0.0+1` 起算（`devtools/game-versions.json`），与 eraTW 的包名/版本线互不覆盖。

## 反馈与贡献

Issue 与 PR 均按 [CONTRIBUTING.md](CONTRIBUTING.md) 的人工审核协助规范处理（本仓没有自动分诊或自动合并机器人）；安全漏洞请按 [SECURITY.md](SECURITY.md) 私下报告。

## 许可证与归属

- 本仓壳层来自 [eratw-pocket](https://github.com/Poboking/eratw-pocket)，遵循 **GPL-3.0**（见 [LICENSE](LICENSE)），
  原作者 Poboking 及贡献者。本仓是 `eratw-pocket@087e9a952` 的冻结 fork。
- 引擎仓 [Kotera](https://github.com/Poboking/Kotera) 遵循 **MIT**（见 `Kotera/LICENSE`），子模块 pin `1543e29f3a7cf463b66178ca170229d116a23ff1`（`git submodule status` 回读，2026-12-13 上游同步）。
- 本仓 Git 源码不包含任何游戏脚本或资源数据；Releases 附件中的成品 APK 属第三方游戏兼容性移植产物，其版权归属、来源快照与异议处理见 [成品包分发与版权说明](docs/releases.md)。
