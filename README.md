# EraPorter

**erATW Pocket 的冻结 fork，外加一套「批量打包工具 + 每游戏 profile」。**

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

`batch/games.tsv` 每行的 `engine_try` 是逗号分隔的回退顺序；`status` 由 build_all 回写 PASS/FAIL，
失败原因写在 `notes` 的 `run …` 段。

## 已知问题 / 风险

- 本仓是「app 仓 + Kotera 子模块」布局，而部分 `devtools/` 脚本按旧单仓路径找 `specs/`。
  `batch/build_all.py` 出包期间会临时把 `<仓根>/specs` 接到 `Kotera/specs`，结束即摘除（不落常驻文件）；
  若 `specs/` 已由人放好则原样使用。出包脚本真被修好后此桥自动变成无害冗余。
- 默认 `--offline --no-update --allow-debug-sign`：**不上报、不内置更新源**；`--allow-debug-sign` 只是出包脚本的参数名，**不等于用 debug 证书签名**——本批 14 包实测签名证书为发布证书 `CN=eratw-android-port, OU=release, O=eratw-port, C=CN`（`apksigner verify --print-certs` 读数，SHA-256 `e2fad8c6342ca97a…`），仍只适合内测分发。
- 出包期间**不要同机并行其它 Gradle 构建**（会互相拖慢数倍）。
- 游戏根里的 `.git` / 存档 / 多余文件会被一并考虑进随包资源，发行前建议用干净的玩家树。
- 签名/版本：第三方包版本线各自从 `1.0.0+1` 起算（`devtools/game-versions.json`），与 eraTW 的包名/版本线互不覆盖。

## 许可证与归属

- 本仓壳层来自 [eratw-pocket](https://github.com/Poboking/eratw-pocket)，遵循 **GPL-3.0**（见 [LICENSE](LICENSE)），
  原作者 Poboking 及贡献者。本仓是 `eratw-pocket@087e9a952` 的冻结 fork。
- 引擎仓 [Kotera](https://github.com/Poboking/Kotera) 遵循 **MIT**（见 `Kotera/LICENSE`），子模块 pin `6fffe0e2a4de5b6f15b5dd2c7120e47edd2cfc12`（`git submodule status` 回读）。
- 本仓**不包含任何游戏数据**；游戏内容版权归各自原作者，请自行合法获取。

---

## English (short)

EraPorter is a frozen fork of eratw-pocket (GPL-3.0) that bundles a batch packaging toolchain for multiple
era games: each game gets its own Android profile (`ports/<id>/profile.json`, `ports/<id>/engine.config.json`),
and `python batch/build_all.py` compiles the ERB corpus, builds the APK with the existing
`devtools/pack_release.py` third-party path, and archives it under `out/<id>/` with sha256 + manifest.
Requirements: JDK 17, Android SDK, Python 3.10+ with PyYAML, the `Kotera` submodule checked out, and your
own legally-obtained game data under `C:/game`. This is a one-off frozen project; see FROZEN.md.
Engine: Kotera (MIT). No game data is included in this repository.
