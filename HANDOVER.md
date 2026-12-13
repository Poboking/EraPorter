# HANDOVER — EraPorter 长途任务交接（2026-12-13 更新；原 2026-12-11 15:30）

接手者只需读这一份。所有判据都有可执行命令，别靠记忆。

## 0. 现状一句话

**18 款 era 游戏全部打包成独立安卓 APK 并发布（v1.1.3，19 资产 / 2 640 MB；eratk 于 2026-12-13 补齐，尚未进 Release）；Rust 编译链已换链并对 8 款实行「三件逐字节相等」准入门禁；四条闸全绿；剩 4 项 backlog（都不阻塞发布）。**

### 0.1 2026-12-13 引擎同步（Kotera `5300cf30` → `1543e29f`）

- **来源**：上游 Kotera main `1543e29f`（Merge PR #5 `sync/monorepo-20261211`），含 `fb7523a` 的 12-11 引擎侧整包：core-platform 模块下沉、ABI 35、ManifestCodec `/11` 文案与判据、erbcc-rs 12-11 增量。
- **本仓改动**：① 子模块 pin 升到 `1543e29f`；② `app/src/main/assets/mod-api-abi-compat.tsv` 补 32–35 四行恒等映射（`ModApi.VERSION` 31→35：`characterRead` / 发现面三件套 / `eraCall` / `characterWrite`+`arrayWrite`，行号照 `ModApi.kt:233-283`）；③ **行为对照基准重采**：`ModImportBehaviorParityTest` 的 `import-behavior-golden.txt` 按新 pin 重采——引擎把 `.assetmap` 写侧 magic 升到 `ERATW-ASSETMAP/2`（新增 `FILE` 路径级覆盖类，读侧 `ACCEPTED_MAGICS` 两版全收），437 行快照里只有 9 条 assetmap digest 变，其余事实一字不差；`BASE_REF` 已登记首采/重采两个提交；④ README / FROZEN / 本文件 pin 同步。**app/platform/mod-host/render-canvas 源码（断言之外）一行未改**——新 face 全部由引擎侧 `ModContextImpl` 装配，壳层只读 `ModApi.VERSION`，编译即通过。
- **验证读数**：`:app:compileDebugKotlin` BUILD SUCCESSFUL（11m09s，冷态）；`:app:compileDebugUnitTestKotlin` + `:mod-host:test` BUILD SUCCESSFUL（2m53s）；`:app:testDebugUnitTest` **3375 tests / 0 failed / 27 skipped**（6m11s）；`gates.py` 三步 PASS（manifest 5.6s / 对拍 46.1s 7 行成立 / 红线 52.9s，`b4fc959b` / `37865257` / `10889c63` 三件不变）。
- **关键一点**：对拍与红线是在 `cargo build --release --offline` 用**新源码重编** `erbcc.exe`（2m14s）之后跑的，逐字节仍相等 ⇒ 上游 erbcc-rs 12-11 增量对产物零漂移。
- **未做**：没有重出 17 个 APK（pin 变更只影响编译链与 mod-api 面，已发资产未动）。要重出时按 §5 `python batch\build_all.py --resume`，再跑冒烟与 `gates.py`。

### 0.2 2026-12-13 `param-defaults` 收口：复核 + 补「两腿仍等」的复验通道

- **结论**：`program.meta` 的 `param-defaults` 段在 12-11 整包 `67971d5`（meta 三处对齐）+ `e848c28`（eraFL 装载序归因）里就收口了，**不是欠账**。erafl / eramaouex 的生产链也早已走 Rust 腿（`build_all --dry-run` 的 auto 四条全过）。
- **本轮实测（pin `1543e29f`，两腿当日同源重编）**：erafl `em_ee_1824_v22` 与 eramaouex `v24_1824` 的 `erbc / meta / stmt.idx / manifest` **四件逐字节等**；墙钟 Rust 3.2 s vs Kotlin 16.9 s（5.3x）、1.1 s vs 7.5 s（6.9x）。
- **本仓改动**：① `batch/parity_audit.py` 新增 `--dual`（同语料再跑 Kotlin 腿四件互比；登记表只证明「Rust 没漂」，证明不了「与 Kotlin 仍等」）；② `batch/rust-parity.tsv` 两行 `verified_at` → 2026-12-13，备注写清四件字节数与倍数；③ `docs/RUST-CHAIN.md` §5.1 条目关闭（写明收口提交与读数）、§5.5 补注、§9 写 `--dual` 用法。**引擎侧零改动**（不需动子模块）。
- **同批实测未登记**：erainschool / erakancolle 四件仍不等（erbc 差 1,596 B / 70 B，属语句族/编码面残差）；rorona 两腿同拒；eramegaten 语料根是 `eraMegaten/data`，本批未跑。
- **复验命令**：`$env:JAVA_HOME='C:\DSH\jdk17'; python batch\parity_audit.py --only erafl,eramaouex --dual`。

### 0.3 2026-12-13 第 18 款 eratk（eraTohoK 魔改版 11.06测试版）适配

- **语料**：`C:\game\eratk 魔改版 11.06测试版\strong eratk 2`（根下还套一层 ⇒ `games.tsv` 的 `game_root` 必须写到 `strong eratk 2`；`scan_game.py` 只对 `data/` 这类点名，不点名它）。8031 文件 / 314.9 MiB；ERB 3122（63.3 MB）/ CSV 209 / resources 716（176.5 MB）；非 ASCII 文件名 71%。
- **引擎档**：随包 exe 是 `Emuera.NET 1824+v24+EMv18+EEv56.exe`（+EM 与 +EE 同现）⇒ 首选 `em_ee_1824_v22`，回退 `v24_1824 → snake_4981`。**em_ee 与 v24 两档都能 0 失败编过**（v24 的 GETNUM/RELATION 方言差异本语料零命中：`GETNUM(NICKNAME|MASTERNAME)`、`RELATION:1:` 各 0 处）。
- **唯一适配缺陷（语料笔误，不是引擎缺陷）**：`ERB/SYSTEM/NEWLOOP_Protectorate.ERB:62` 的 `VARSET NAME_AFTER_GOODS_EXECUTED, 0` 把整数 0 赋给 `#DIMS SAVEDATA` 二维字符串数组（声明在 `ERB/SLG/SLG_VARIABLE_EXECUTE.ERH:11`）。原版同拒：`reference/emuera-cs/MinorShift.Emuera.GameProc.Function/ArgumentParser.cs:1813-1817` 按 `GetOperandType()` 不等判 `NotMatchTwoArg`（level 2）⇒ `@NEWLOOP_RESET_VARS_EXECUTE` 整切片不可用。PC 侧从未暴露，只因语料 `emuera.config` 写着「関数が見つからない警告の扱い:IGNORE」。修法 = 声明式补丁改成 `""`（`ports/eratk/compat/patches/01-goods-executed-str-reset.patch`，fuzz 0、反向可还原），周回重置函数恢复可用。
- **读数**：`:tools:erbcc:compileCorpus`（em_ee_1824_v22，kotlin 腿）3122 文件 / 19436 切片 / **失败 0 / 解析失败切片 0** / 事件入口 2（27.2 s）；`program.erbc` 100,925,579 B；APK `out/eratk/eratk-1.0.1+2-825068d-dirty-full-ccbe27bc.apk` 236.7 MiB（248,242,998 B）sha256 `ccbe27bc…`；`validate_port --port eratk` **8/8 PASS**（含 inv2 补丁 pristine 预演、inv5 源语料哈希 `c4a5d5374d4d` 三次一致）。
- **模拟器冒烟**：`smoke2.ps1 -Ids eratk` PASS —— A 首屏「eratk魔改版11.06 · 使用说明」→ B 正片（剧本选择页，diff 94.2% / 墨迹 3.4% / 正文 177 行）→ C 选「幻想郷大戦（新手推荐❤）」+「继续 ▶」推进；红词 0 / 被测 pid FATAL 0。
- **踩坑（新会话别再撞）**：① 连跑两次 `build_all` 会留下多个 Gradle/Kotlin daemon，本机 15.8 GB 内存会被吃到只剩 0.7 GB，下一次 `:core-vm:compileKotlin` 直接**无输出退 -1（4294967295）**——这不是引擎缺陷，是 OOM；开跑前 `Get-Process java | Stop-Process -Force`。② 上一轮被中断的构建会留下写坏的 `render-api/build/libs/*.jar`，报 `Could not create ZIP`——良性的假崩，杀掉 daemon 后重跑即可。③ 补丁 body 行必须带**行首空格前缀 + 语料原始的 CR**，漏了空格报「非法 hunk 行」，用 `batch/compat_model.verify_patch_on_pristine()` 先预演再跑全量。
- **未做**：没进 Release（v1.1.3 仍是 17 款），没在真机上复验（本机只有模拟器）；Rust 腿未接（新语料 `CLOTH` 等装载序键未冻结，`erbcc-rs` 会 fail-closed 报 `missing-collation-key`）。


### 0.3 2026-12-13 两条长悬优化落地：Gradle build cache + erbcc 新鲜度闸

- **`gradle.properties` 开 `org.gradle.caching=true`**：此前只有 `devtools/pack_release.py` 自带 `--build-cache`，人工
  `gradlew :app:compileDebugKotlin` / 单测是冷跑（11m09s）。现在本地 build cache 对所有人手/脚本的 Gradle 调用生效，
  缓存目录 `%GRADLE_USER_HOME%/caches/build-cache-1`。实测 `:render-canvas:clean + :render-canvas:compileDebugKotlin`
  第二次 `FROM-CACHE`（2m17s → 秒级任务执行，时间几乎全在配置与 Kotera buildSrc）。
- **`batch/build_all.py` 选腿 ① 加新鲜度**：`Kotera/**/*.rs|*.toml` 最新 mtime 比 `erbcc.exe` 新 ⇒ 真跑先
  `cargo build --release --offline` 重编一次，失败记 ①b 回退 Kotlin（`--no-rust-rebuild` 可直接关掉）。
  动机：升 pin 后 git checkout 把源码 mtime 刷成当前时间而 exe 还是旧的，产物/对拍/红线全拿同一个旧 exe 比，查不出来。
- **实测**：touch `src/main.rs` ⇒ `stale=True`（落后 1 分钟）；真跑口径自动重编 9.0 s ⇒ `stale=False`、sha 从 `c0a1bac1…`
  变 `9c4f92ed…`；`--no-rust-rebuild` 下 erafl 三档全 `腿=kotlin`、理由 ①b。

## 1. 仓库与远端

| 项 | 值 |
|---|---|
| 工作目录 | `C:\DSH\eratw-public\EraPorter`（引擎是子模块 `Kotera/`） |
| EraPorter 远端 main | `240972497a5b627ef469b7b0696d08bc08bcef1e`（README 头部重做：`assets/logo.svg` + 四行徽章矩阵，三语对齐；此前 `8228508`） |
| Kotera 远端 main | `1543e29f3a7cf463b66178ca170229d116a23ff1`（2026-12-13 同步；此前 `5300cf30`） |
| 发布 | `v1.1.3-batch-20261211` = Latest（17 APK + MANIFEST + SMOKE-SUMMARY） |
| 推送上通道 | **`github.com:443` 直连不通**；本机 Clash 开在 `http://127.0.0.1:7890`，所以：拉取用 `git -c http.proxy=http://127.0.0.1:7890 fetch/pull`（子模块各自加），推送一律用 `python devtools\gh_api_push.py --repo Poboking/<Repo> --worktree <dir> --branch main [--include-submodules]`（走 api.github.com，直连可用；`gh` 已登录 Poboking） |

## 2. 开工先跑这四条（任何改动前/后都跑）

```powershell
cd C:\DSH\eratw-public\EraPorter
Get-Process java,qemu-system-x86_64-headless -ErrorAction SilentlyContinue | Stop-Process -Force   # 红线要 ~9 GB
python batch\gates.py                  # 1 manifest + 2 对拍登记审计 + 3 eraTW 红线  （实测 ~37 s，全 PASS 才算健康）
python batch\gates.py --with-validate  # 再加 4：17 款声明闸（~58 s）
```

单独跑：`python batch\redline_check.py`（红线）/ `python batch\parity_audit.py`（8 款登记复验）/ `python batch\validate_port.py --all` / `python batch\manifest.py --check`。

## 3. 18 款 port 现状

| id | 游戏 | 包名 | 版本 | 引擎档 | 腿 | 体积 |
|---|---|---|---|---|---|---|
| akumamaid | eraAkumaMaid | com.eraporter.akumamaid | 1.0.8+9 | v24_1824 | Kotlin | 107.5 MiB |
| eraav | eraAV | com.eraporter.eraav | 1.0.6+7 | v24_1824 | Rust | 40.3 MiB |
| eraawt | eraAWT | com.eraporter.eraawt | 1.0.4+5 | v24_1824 | Rust | 45.2 MiB |
| erafgok | eraFGOK | com.eraporter.erafgok | 1.0.3+4 | v24_1824 | Kotlin | 78.8 MiB |
| erafl | eraFL | com.eraporter.erafl | 1.0.9+10 | em_ee_1824_v22 | Rust | 61.7 MiB |
| erainschool | eraInSchool | com.eraporter.erainschool | 1.0.3+4 | v24_1824 | Kotlin | 49.7 MiB |
| erakancolle | eraKanColle | com.eraporter.erakancolle | 1.0.4+5 | v24_1824 | Kotlin | 75.1 MiB |
| eramaouex | eraMaouEx | com.eraporter.eramaouex | 1.0.4+5 | v24_1824 | Rust | 42.3 MiB |
| eramegaten | eraMegaten | com.eraporter.eramegaten | 1.0.2+3 | em_ee_1824_v22 | Kotlin | 220.8 MiB |
| eraocg2 | eraOCG2 | com.eraporter.eraocg2 | 1.0.3+4 | em_ee_1824_v22 | Rust | 194.3 MiB |
| eraqueenaplus | eraQueenA+ | com.eraporter.eraqueena | 1.0.4+5 | v24_1824 | Rust | 42.5 MiB |
| erasqc | eraSQC | com.eraporter.erasqc | 1.0.3+4 | em_ee_1824_v22 | Kotlin | 165.8 MiB |
| eratohoreverse | eratohoReverse | com.eraporter.eratohoreverse | 1.0.9+10 | v24_1824 | Rust | 45.8 MiB |
| eratohoymaem | eratohoYMAEM | com.eraporter.eratohoymaem | 1.0.2+3 | em_ee_1824_v22 | Rust | 71.6 MiB |
| eratwmaou | eratw魔王改版 | com.eraporter.eratwmaou | 1.0.0+1 | snake_4981 | Kotlin | 725.6 MiB |
| eratwt4 | eratw画蛇添足版4.980 | com.eraporter.eratwt4 | 1.0.0+1 | snake_4981 | Kotlin | 474.6 MiB |
| eratk | eratk魔改版11.06 | com.eraporter.eratk | 1.0.1+2 | em_ee_1824_v22 | Kotlin | 236.7 MiB |
| rorona | Rorona | com.eraporter.rorona | 1.0.3+4 | em_ee_1824_v22 | Kotlin | 198.7 MiB |

## 4. Rust 编译链：门槛与现状

- **准入闸**：`batch/rust-parity.tsv` 登记 8 款（eraav / eraawt / erafl / eramaouex / eraocg2 / eraqueenaplus / eratohoreverse / eratohoymaem）。只有「本次产物三件 sha == 登记值」才允许 `auto` 走 Rust，否则自动回退 Kotlin 并记 `RUST_GATE_PARITY`。
- **红线**：eraTW 4.981（`eraTW4.981-261116-EAGLOV3`，档 `snake_4981`）三件 = `b4fc959b…` / `37865257…` / `10889c63…`，基线在 `batch/redline-expected.json`。**任何 erbcc-rs 改动必须红线 PASS 才准交。**
- **对拍纪律**：`ERBCC_META_SCAN_CACHE=0` + `ERBCC_PARSE_CACHE=0`（缓存键不含二进制 digest，会给出假绿/假红）；cwd 必须在 `Kotera` 仓根（否则 `compiler-digest` 算不出）。
- **已知缺口**：Rust 无 compat 档 ⇒ `akumamaid / erafgok / erasqc / eramegaten` 只能走 Kotlin；选腿规则 ③ 已改成**能力探测**（读 `--help` 有没有 `--allow-parse-failures`），将来 Rust 接上时 `build_all` 一行不用改。见 `docs/RUST-CHAIN.md §10`。

## 5. 出包与冒烟

```powershell
python batch\build_all.py --only <id>            # 单款；--compiler auto|rust|kotlin；--dry-run 只打印
python batch\build_all.py --resume               # 断点续跑
# 冒烟（必须 pwsh 7，powershell 5.1 会按 ANSI 解码直接语法崩）
pwsh -NoProfile -File out\emulator-smoke2\logs\smoke2.ps1 -Ids "<id>" -SkipBoot
```

- 模拟器：AVD `eratw_api34`（x86_64 + `libndk_translation`，arm64 包可装）；adb `C:\DSH\android-sdk\platform-tools\adb.exe`；冷启参数 `-no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096`。
- harness 已收仓：`devtools/smoke/smoke2.ps1`（含「二级菜单追层」：OPTION_RE 认 开始游戏/開始遊戲/スタート/START，最多连点 2 层）；运行时用的是 `out\emulator-smoke2\logs\smoke2.ps1`，两者保持同步。
- 判据：A 首屏 → B 进正片（diff/正文/canvas 墨迹三选一）→ C 推进；**红词命中即 FAIL**；FATAL 只算被测 app pid。

## 6. 踩过的坑（照做能省几小时）

1. **内存**：eraTW 全量编译峰值 ~9 GB。跑红线/大包前先杀 java + qemu，OOM 表现是 `memory allocation of N bytes failed`，重试 2–3 次通常就过。
2. **gradle 必须单飞**：本机 8 核 16 GB，两路并发会出现 `zip END header not found`、Kotlin `RAW_FIR→TYPES`、`Could not pack tree 'classpathSnapshotDir'` 这类**假崩**；并发还会把上一轮产物清掉。
3. **对拍必关缓存**：见 §4。
4. **控制台乱码 ≠ 数据损坏**：cp936 控制台把 UTF-8 显示成乱码过两次，判别一律用 codepoint / 字节比对。改 `batch/games.tsv` 用 **Python utf-8 读写**，别用 PowerShell `Set-Content`。
5. **中文文件名**：`build_all` 已把非 ASCII 归档名 ASCII 化（退回 `out/<id>` 的 port id），包内显示名仍是中文。
6. **`git update-index --cacheinfo` + `git commit` 写在同一段 PowerShell 里会静默不生效**（报 `no changes added`）⇒ 拆成两次独立调用。
7. **子模块 pin**：api-push 打的是 squash 提交，本地子仓 HEAD 与远端 sha 不同 ⇒ 用索引里的值（`--include-submodules` 已修好，会打印 `S gitlink ...`）。
8. **冒烟 harness 只认 pwsh 7**。
9. **fast-path 陷阱**：远端提交不在本地 git 时，`gh_api_push` 走 blob 逐路径比对（慢路径）—— 该路径原本不比对 gitlink，已修。

## 7. 遗留 backlog（含根因，按价值排序）

**已关闭**：`program.meta` 的 `param-defaults` 段（12-11 `67971d5` 已收口，2026-12-13 双跑复核见 §0.2）；这解释了「erafl / eramaouex 从 Kotlin 转 Rust 可省 5–45 s」为何无待办——两款早在 Rust 腿上。

### 7.1 eraTW 系「口上/剧本设定」屏页脚伪按钮点不动（玩家手感，值得修）
- **现象**：`［退出］/［下一页］/［跳转首页］` 点了没反应；`keyevent 66/62` 无效；`BACK` 直接退桌面。同屏列表项点击正常。
- **根因（已实测，不是推测）**：引擎侧 `chips`/`hits` 全对（`DevTools tap 1005 1000 → 命中并提交`）；断在 **UI 壳输入面板层** —— 输入条是底部**覆盖层**（`app/.../ShellUi.kt:1644-1650`）盖住 `y≥740`，而页脚伪按钮在 `y=856…984`；`InputAutoOpen` **只有浮出没有收回**，交完名字后条一直挂着；放大器是 `Kotera/render/.../LeanOptionFilter.kt:59-63` + `RailOptionRules.kt:63` 的 `hideUnnumbered` 让右栏也不收这些无编号按钮；`MainActivity` 无 `OnBackPressedCallback`。
- **修法**：① `InputAutoOpen` 加对称收起（`!needsTyping` 满一个 settle 就去）② `onBackPressedDispatcher` 接 BACK（面板展开先收面板 → 否则 `dispatchKey(KEYCODE_ESCAPE)` + `submitSkip` → 都没有才 `finish()`）③（可选、风险高）`hideUnnumbered` 不得藏唯一通路。
- 详细记录在 `FAILURES.md` 末节。

### 7.2 第 19 款「eratw 原生官方版 4.842」试制
- 语料 `C:\game\eratw原生官方版4.842`，`scan_game.py` 已过（failures 0 / warnings 1）。照 `ports/eratwt4/` 抄三件即可，约 20 分钟（422 文件级语料，Kotlin 腿）。

### 7.3 Rust compat 档 M0（不紧急）
- `docs/RUST-CHAIN.md §10`：三步走（M0 接口就位 → 先单独合入覆盖闸 carve-out 并用红线证明零漂移 → M1 只做「行级失败 ⇒ 整切片 THROW 桩」）。已裁决**现在不做**。

### 7.4 真机矩阵（BLOCKED）
- 本机只有模拟器；所有读数来自 AVD + 桌面 vmdbg。有真机接入后优先补。

## 8. 新会话开工清单

1. `cd C:\DSH\eratw-public\EraPorter`；`git status` 应为干净（只可能有 `M Kotera` 的 sha 显示差异，内容同树）。
2. 跑 `python batch\gates.py`，三步全 PASS 再动手。
3. 要改编译器 → 只碰 `Kotera/tools/erbcc-rs/**`，改完跑 `gates.py` + `cargo test --offline --lib`。
4. 要加游戏 → `batch/games.tsv` 登记 → `ports/<id>/` 三件 → `build_all --only <id> --compiler kotlin` → `validate_port --port` → 冒烟 → `gates.py`。
5. 要发版 → `manifest.py --check` → `gh release create/upload`（见 §1 通道）→ 旧版标「已被取代」。

## 9. 关键文件索引

| 文件 | 作用 |
|---|---|
| `batch/build_all.py` | 出包主流程（选腿 / 键表 / 对拍闸 / 版本账本） |
| `batch/gates.py` | 组合闸（manifest + 登记审计 + 红线 [+ validate]） |
| `batch/redline_check.py` + `batch/redline-expected.json` | eraTW 主语料红线闸与基线 |
| `batch/parity_audit.py` | 登记复验用当前二进制重编 Rust 腿；`--dual` 再跑 Kotlin 腿四件互比（证明「两腿仍逐字节等」） |
| `batch/validate_port.py` | 17 款声明闸 inv0–inv7 |
| `batch/rust-parity.tsv` | 对拍登记表（准入名单 + 三件 sha） |
| `devtools/smoke/smoke2.ps1` | 冒烟 harness（收仓版） |
| `devtools/gh_api_push.py` | api.github.com 推送（含 gitlink 支持） |
| `devtools/pack_release.py` | gradle 参数 / 五步体检 / 归档（`ascii_artifact_stem` 在此） |
| `docs/RUST-CHAIN.md` | Rust 链全部口径（§8 收口、§9 闸、§10 compat） |
| `PACK-REPORT.md` / `FAILURES.md` / `MANIFEST.tsv` | 出包报告 / 已知缺陷 / 产物清单 |
