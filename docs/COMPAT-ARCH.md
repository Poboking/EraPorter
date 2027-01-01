# 每游戏兼容架构与契约（COMPAT-ARCH）

> **文档定位**：本文是 EraPorter **兼容契约的唯一权威正文**，也是维护者与外部贡献者的实施手册，
> 覆盖三层分离、端口目录、`compat.yaml` schema v1、五段流水线、六条不变量与验证接口。
> 原内部 `compat-series` 契约 v1 的约束已全部内化到本文 §1–§8，本文不再引用仓外文件作为最高裁决依据。
> **数据时效**：逐游戏兼容矩阵以脚本生成的 [compatibility.md](compatibility.md) 与 `ports/<id>/compat.yaml` 为准；
> §9 为早期接线历史快照，只作排障背景，涉及「现在几款在册 / 是否接线」一律按命令回读。

---

## 1. 一句话架构

三层分离（引擎 / 语料缺陷 / 原生扩展）+ **所有 port 共用一条流水线** + **六条不变量当闸**；
游戏差异只允许是 `ports/<id>/` 下的数据，**禁止在 Python / Kotlin 里按游戏 id 写分支**。

一条 port 的完整语义 = 「它属于哪一层」的裁决 + 「数据文件怎么声明」+ 「闸怎么验」。本文按这个顺序讲。

---

## 兼容矩阵（引擎档 × 方言 × 在用游戏）

> **快照口径**：本表数字由 `MANIFEST.tsv`（`python batch/manifest.py` 生成）+ 各 `out/<id>/build-result.json`
> + `ports/<id>/compat.yaml` 汇总；与代码/port 漂移时以这些机器产物为准，再回头修本表。

### 表 1：档位 × 已取证方言分歧（运行期行为）

三 facet 钉死三个**实跑取证**过的引擎分歧；取值与 C# 出处（分叉点本身，非补丁锚）见
`Kotera/core-vm/src/main/kotlin/com/eratw/port/core/proc/RuntimeCompatibilityProfile.kt:126-130`，
缺省取值恒等于 eraTW 4.981 实跑口径。档位能力表（函数面 / 行首命令集合）见
`Kotera/core-vm/src/main/kotlin/com/eratw/port/core/compat/EngineProfileData.kt` 的
`SNAKE_*` / `EM_EE_*` / `V24_*` 表。

| facet（运行期行为） | `v24_1824` | `em_ee_1824_v22` | `snake_4981`（缺省） |
|---|---|---|---|
| 字符串 `>=`/`<=`（`stringCompare`） | `LEGACY_BOTH_LT`（退化成 `<`） | `FIXED` | `FIXED` |
| `GETNUM` 昵称关键字面（`nicknameKeywords`） | `WITH_NICKNAME_MASTERNAME`（四键同投） | `NAME_CALLNAME_ONLY`（`MASTERNAME` 得 `-1`） | `NAME_CALLNAME_ONLY` |
| `RELATION` 逆引表是否收 `Mastername`（`relationMastername`） | `INCLUDED`（`RELATION:1:"主人称呼"` 可解析） | `INCLUDED` | `EXCLUDED`（不可解析） |
| 已发布包在用游戏数（`MANIFEST.tsv` 18 款） | 9 | 7 | 2 |

<!-- BEGIN GENERATED TABLE 2 (gen_compatibility_doc.py) -->
### 表 2：档位 → 在用游戏 → 适配手段

> 本小节由 `python batch/gen_compatibility_doc.py` 自动生成；更多口径与发布清单状态见 [compatibility.md](compatibility.md)。

| id | 游戏 | 引擎档 | 降级切片 | 补丁 | erb 补层 | allowlist |
|---|---|---|---:|---:|---:|---|
| akumamaid | eraAkumaMaid | v24_1824 | 11 | 0 | 1 | Y |
| eraav | eraAV | v24_1824 | 0 | 0 | — | — |
| eraawt | eraAWT | v24_1824 | 0 | 0 | — | — |
| erafgok | eraFGOK | v24_1824 | 4 | 0 | 1 | Y |
| erainschool | eraInSchool | v24_1824 | 0 | 0 | — | — |
| erakancolle | eraKanColle | v24_1824 | 0 | 0 | — | — |
| eramaouex | eraMaouEx | v24_1824 | 0 | 0 | — | — |
| eraqueenaplus | eraQueenA+ | v24_1824 | 0 | 0 | — | — |
| eratohoreverse | eratohoReverse | v24_1824 | 0 | 0 | — | — |
| erafl | eraFL | em_ee_1824_v22 | 0 | 1 | — | — |
| eramegaten | eraMegaten | em_ee_1824_v22 | 5 | 1 | — | Y |
| eraocg2 | eraOCG2 | em_ee_1824_v22 | 0 | 0 | — | — |
| erasqc | eraSQC | em_ee_1824_v22 | 11 | 0 | — | Y |
| eratk | eratk魔改版11.06 | em_ee_1824_v22 | 0 | 1 | — | — |
| eratohoreverse-r9a | eratohoReverse R9A | em_ee_1824_v22 | 0 | 0 | — | — |
| eratohoymaem | eratohoYMAEM | em_ee_1824_v22 | 0 | 8 | — | — |
| rorona | Rorona | em_ee_1824_v22 | 0 | 1 | — | — |
| eratwmaou | eratw魔王改版 | snake_4981 | 0 | 0 | — | — |
| eratwt4 | eratw画蛇添足版4.980 | snake_4981 | 0 | 0 | — | — |

**汇总**：19 个在册端口（其中 18 款进根目录 `MANIFEST.tsv`）；4 款有降级切片共 31 个（akumamaid 11、erafgok 4、eramegaten 5、erasqc 11）；5 款带语料补丁共 12 份（erafl 1、eramegaten 1、eratk 1、eratohoymaem 8、rorona 1）；2 款有 erb 补层共 2 份文件（akumamaid：COMPAT_TR.ERB；erafgok：SYSTEM/EVENT_DAILY/VARIABLE_DAILY.ERH）。
<!-- END GENERATED TABLE 2 -->
---

## 2. 三层分离：差异放哪层，是第一个要拍的板

| 层 | 归属 | 表达形式 | 真实例子 | 这一层**不许**放什么 |
|---|---|---|---|---|
| **引擎层** | Kotera 子模块（`Kotera/`），另含 `Kotera/specs/engine-profiles.input.yaml` 的档位/能力数据 | 引擎语义修复、档位能力表（profile / capability） | **eraMaouEx**：`@函数名(形参)` 括号形参被 Kotera 装载器拒（四棵参考树都接受 = 真 bug），按引擎层直修（`reference/.../ErbLoader.cs:610` 对锚，lane-06b）；port 侧**零补丁**，strict 重出 PASS（327 文件 / 2172 切片 / 失败 0 / degraded 0） | 游戏特有内容的复刻（那是 port 的事）；按游戏 id 开的开关 |
| **语料缺陷层** | `ports/<id>/compat/patches/*.patch` + `compat.yaml` 声明 | 声明式 unified diff，**fuzz=0**，只作用于构建期 staging 副本 | 当前 **0 份在册**：候选（rorona 的 `LOCALS '= %UNICODE(0x2717)%'`、erafgok 的 `{ }` 非数值表达式等）目前**没有 C# 锚、且原版四树同拒**，按 I3 不许登记 patch，只能走 FAIL:A4 或 allowlist 决策（见 `batch/games.tsv` 的 FAIL 行） | 无锚改写；删/加语料文件（补丁只改既有文件）；fuzz>0 靠上下文模糊命中 |
| **原生扩展层** | `ports/<id>/compat/erb/*.ERB` + `compat.yaml.compat.erb` 声明 | 纯 ERB 补层：同名覆盖语料文件、新名追加文件（只进 staging） | **akumamaid**：随包引擎 `Emuera-Anchor.exe` 扩展的原生表达式函数 `TR_NAME` 在 Kotera 里未注册，用 6,485 B 的 `COMPAT_TR.ERB` 复刻（族名/下标/键三条路径；A2 类，证据见 `ports/akumamaid/NOTES.md` §2） | 需要引擎新原语的 hack（应回引擎层）；把 `TR_NAME` 当普通语料函数静默返回默认值（必须按原版语义） |

**分诊口径**（`batch/scan_game.py:21-24` 注释，判定优先级 `scan_game.py:535-536`
= **A4 > A2 > A1 > A3 > OK**）：

- **A1 语料缺 ERB 层**：未定义符号在其它同源语料里有定义（定义层没收进来）；
- **A2 原生扩展**：符号在游戏自带定制引擎 exe 里命中、语料 0 定义（→ 原生扩展层）；
- **A3 档位能力**：命令/保留名的档位差异（→ 引擎层的能力表/档位，不是 port 补丁）；
- **A4 未知 fork 不兼容**：无参考源码、原版四树同拒（→ 净不可修；allowlist 或 FAIL:A4）。

判定顺序很重要：A4/A2 是「归层」结论，A1/A3 是「补齐」结论；A4 只要存在就表示该 port 净不可修，
但 notes 里仍要列全其它可动作项（lead 2026-12-01 口径，见 `scan_game.py:496-536`）。

---

## 3. 端口目录（目标态）

```
ports/<id>/
  profile.json            # 应用身份（包名 / 显示名 / 加载页文案 / tutorialMode）——保持现状
  engine.config.json      # 引擎档声明三键（schema/engine/version）——保持现状
  compat.yaml             # 唯一兼容声明（schema v1，见 §4）
  compat/erb/*.ERB        # 原生扩展层补层（旧布局 compat/*.ERB 仍兼容，但会打迁移 warning）
  compat/patches/*.patch  # 语料缺陷层补丁（unified diff，fuzz 必须 0；当前 0 份在册）
  parse-allowlist.tsv     # 降级切片清单（由 compat.yaml.allowlist.file 引用；可选）
  NOTES.md                # 人读说明：证据、锚、未落地项（数值必须能回指证据）
```

规则与迁移：

1. **缺 `compat.yaml` 不阻塞**：`compat_model.load_port_manifest` 会走「默认空 manifest」
   （`batch/compat_model.py:1138-1212`）：补层按旧目录扫描、allowlist 探测旧文件名、
   smoke=optional，目的是既有 PASS 包零回归。但目标态要求显式声明；strict 包也建议写
   `erb: [] / patches: []`（eraMaouEx 就是这么写的，见 §4.3）。
2. **旧布局 `ports/<id>/compat/*.ERB` 只作兼容**：声明里写 `compat/erb/<名>` 优先；
   命中旧位置会 warning。akumamaid 已完成迁移（`compat/COMPAT_TR.ERB` → `compat/erb/COMPAT_TR.ERB`）。
3. **同一 port 不要既留旧文件又放新文件**：声明式 manifest 下未声明的 `.ERB` 只告警、不参与合并
   （`_scan_stray_erb`，`compat_model.py:994-1008`）——两份副本很容易让人以为还在生效。

---

## 4. compat.yaml schema v1

### 4.1 字段表

| 字段 | 必填 | 类型 | 规则 / 默认 | 校验不变量 |
|---|---|---|---|---|
| `schema` | 是 | int | 只能是 `1` | I1（schema=2 判不支持） |
| `id` | 是 | str | 必须等于端口目录名 | I1 |
| `engine.profile` | 是 | str | 必须在 `ENGINE_PROFILES` 已知档位表；且与 `engine.config.json` 逐键一致；= 实际出包印章 | I1 |
| `engine.try` | 否 | list[str] | 回退顺序，元素都在已知档位表；契约建议首项等于 profile，但实际闸只要求 profile **在列表内**（不在则 compat_model 告警），不要求排第一——eraav 就是 profile=`em_ee_1824_v22`、try 首项 `v24_1824` 的在册实例 | I1（未知档位判红） |
| `compat.erb` | 否 | list[str] | 文件名相对 `compat/erb/`；文件必须存在 | §3 流水线（overlay） |
| `compat.patches` | 否 | list[map] | 见 4.2；空列表 = 无补丁 | I2 / I3 |
| `compat.patches[].path` | 是 | str | 相对 `compat/patches/` 的文件名 | I2 |
| `compat.patches[].reason` | 是 | str | **为什么必须改**（不许复述现象） | I3 |
| `compat.patches[].anchor` | 是 | str | C# `文件:行号`；确实无锚写 `TODO(verify)` | I3 |
| `compat.patches[].files` | 是 | list[str] | 相对 **ERB 根**（= `<game_root>/ERB`）的路径；必须与补丁实际触碰**逐条相等** | I2 |
| `compat.patches[].scope` | 否 | str | `debug` / `runtime` / `mixed`，缺省 `mixed` | I3（扩展校验） |
| `compat.patches[].expected_removed_failures` | 否 | int | 预期消掉的失败条数（≥0），仅记录 | — |
| `allowlist.file` | 否 | str | 相对 port 目录；**缺省 = strict 档**（失败集合必须为空） | I4 |
| `verification.smoke` | 否 | str | `required`（默认）/ `optional` | I6 |

已知档位表的唯一事实源 = `Kotera/specs/engine-profiles.input.yaml` 的 targets 段；
`batch/compat_model.py:87-92` 与 `batch/build_all.py:55-63` 都是它的投影（改档位要先改 specs 再同步投影）。

### 4.2 补丁地图的字段

```yaml
  patches:
    - path: rorona-locals-quote.patch      # compat/patches/ 下的文件名
      reason: "LOCALS 字符串赋值行被原版解析为格式化字符串，本语料依赖字面量语义"  # 为什么改
      anchor: "reference/emuera-cs/.../ArgumentParser.cs:1024-1040"              # 或 TODO(verify)
      files: ["RORONA/xxx.ERB"]            # 相对 ERB 根；= 补丁实际触碰的文件集合
      scope: runtime                       # debug | runtime | mixed
      expected_removed_failures: 1
```

> 上面是**字段示意**；现网在册补丁见本文开头「兼容矩阵」表 2（当前 18 款中 4 款共 11 份）。
> patch 文件本体是标准 unified diff，路径写 **ERB 根相对**（如 `a/RORONA/xxx.ERB`），
> 不要写成 `a/ERB/RORONA/xxx.ERB`（官方模型会按 ERB/ERB/… 找不到文件）。

### 4.3 真实例子（逐字取自仓内）

**akumamaid（原生扩展层 + allowlist，PASS）** —— `ports/akumamaid/compat.yaml`：

```yaml
schema: 1
id: akumamaid
engine:
  profile: v24_1824
  try: [v24_1824, em_ee_1824_v22, snake_4981]
compat:
  erb: [COMPAT_TR.ERB]
  patches: []
allowlist:
  file: parse-allowlist.tsv
verification:
  smoke: required
```

**eraMaouEx（strict，零补层零补丁，PASS）** —— `ports/eramaouex/compat.yaml`：

```yaml
schema: 1
id: eramaouex
engine:
  profile: v24_1824
  try: [v24_1824, em_ee_1824_v22, snake_4981]
compat:
  erb: []
  patches: []
verification:
  smoke: required
```

两例对照就是「归层裁决」的产物：**akumamaid 的差异在原生扩展层，eraMaouEx 的差异在引擎层**，
后者的差异已经修在 Kotera，port 侧就该是空声明。

---

## 5. 五段流水线（所有 port 共用）

契约 §3 写的是 7 个编号步；按职责归并成 **5 段**，逐段对应关系如下。任何一段失败都**立即中止本 port**，
不许「跳过该段继续出包」。

| 段 | 契约步 | 做什么 | 输入 → 输出 | 失败处置 |
|---|---|---|---|---|
| **① stage + 补层 + 打补丁** | §3.1–3.3 | 镜像原语料到 `build/compat-staging/<id>/`；`compat/erb/*.ERB` 覆盖/追加到 staging 的 `ERB/`；按 `compat.yaml` 顺序应用补丁（fuzz=0） | 原语料（只读）+ port 数据 → staging 树 | 补丁不可应用 / 补层缺失 ⇒ 停，不许降级继续 |
| **② compile** | §3.4 | strict；仅当 `allowlist.file` 在册时走 compat 档（`-PcompileMode=compat -PallowParseFailures=…`）并记 degraded | staging/ERB → `erbc.v1` 产物 | 编译失败 ⇒ 按 games.tsv 的 `engine_try` 换档重试 |
| **③ pack** | §3.5 | `devtools/pack_release.py` 第三方通道（foreign-corpus/offline/no-update/allow-debug-sign） | erbc + 资料 → APK | 出包失败 ⇒ 分类（确定性失败不换档） |
| **④ verify** | §3.6 | sha/bytes/aapt2/zip/manifest degraded 体检 + vmdbg 冒烟（`smoke=required` 时 fail-closed） | APK → 体检读数 + `verify_apk_smoke` JSON | 任何一项不过 ⇒ 不许归档 PASS |
| **⑤ 记账** | §3.7 | 写 `out/<id>/build-result.json` + `out/<id>/compat.txt`（补层/补丁/降级清单 + 源哈希） | 全过程读数 → 机器/人读留痕 | 缺留痕视同未验证 |

**staging 的四条硬约束**（这层最容易出事故）：

0. **payload-gated**：仅当 compat.yaml 声明了 `compat.erb` 非空或 `compat.patches` 非空时才镜像语料到
   `build/compat-staging/<id>/`；无 payload 的 port 直接用原语料根（契约 §3.1，保证既有包的
   corpus-root / 字节零回归）。所以 strict 空声明的 port 不会凭空多出一份 staging 副本。
1. 原语料（`<游戏根基址>/...`）**只读**；补丁只作用于 staging。I5（前后哈希不变）就是这条的闸。
2. staging 用 **目录 junction + 文件硬链接** 镜像（`batch/compat_model.py:844-901` 的
   `stage_corpus` / `overlay_erb`）——**硬链接文件不能原地改写**，否则会打穿到原语料。
   补丁必须「读原字节 → 生成新字节 → 原子写回/解链」（`compat_model.apply_patch_to_tree`，
   `compat_model.py:812-835` 用 `write_file_atomically`），不许 `open(...,"a")` 直接改。
3. 补丁按声明顺序应用、失败即停；**每份补丁先对 pristine 做一次 fuzz=0 预演 + 反向还原检查**
   （`verify_patch_on_pristine`，`compat_model.py:758-809`），预演不过不许进 staging。

---

## 6. 验证闸：六条不变量（契约 §2）

| # | 不变量 | 判据 | 实施位置 | 失败表现 |
|---|---|---|---|---|
| I1 | engine.profile 在已知档位表且与实际印章一致 | `engine.config.json` 三键 == `ENGINE_PROFILES[profile]`；印章权威顺序 = `out/<id>/build-result.json.engine_profile` → APK 内 `engine-profile.json` → MANIFEST.tsv | `compat_model.load_port_manifest` + `validate_port.check_inv1_engine`（`batch/validate_port.py:234-317`） | validate_port `inv1-engine FAIL`；构建侧档位表不一致直接报错 |
| I2 | 每份补丁对 pristine `fuzz=0` 可应用且只改 `files` 声明 | 行号/上下文逐字节命中（不搜偏移）；实际触碰集合 == files 集合；反向应用逐字节还原 | `verify_patch_on_pristine`（`compat_model.py:758-809`）；`validate_port.check_inv2_patches` | `inv2-patches FAIL` + 具体不可应用原因 |
| I3 | 每份补丁有 reason + (anchor 或 `TODO(verify)`) | reason 非空；anchor 带 `文件:行号`，或显式 TODO(verify)；scope 合法 | `validate_port.check_inv3_patch_meta`（`:346-375`） | `inv3-patch-meta FAIL` |
| I4 | allowlist 与当次编译失败集合**逐条相等**；strict 档必须为空 | 集合差两个方向都判红：清单外失败（unexpected）/ 清单未命中（stale，再分 absent/drifted 两桶） | erbcc `Main.kt:566-601`；`validate_port.check_inv4_allowlist`；`batch/build_all.py:537-552` | erbcc 退 1 并打印「容错清单外的失败」/「容错清单已过期」/「源文件不在语料根」三桶之一 |
| I5 | 原语料前后哈希不变 | 整树指纹（路径+字节 sha256，与 mtime 无关）前后一致 | `corpus_digest`（`compat_model.py:546-568`）；`validate_port.check_inv5_pristine`；`selftest_compat.py` 的 stage+overlay+patch 实跑 | 哈希变化 ⇒ I5 FAIL；旧包未记源哈希 ⇒ WARN（重出后闭合） |
| I6 | `smoke=required` 时出包验证阶段必须有 vmdbg 冒烟 pass | `verify_apk_smoke.py --json-out` 的 JSON：`load_ok`/`config_ok`/`probe_ok` 全 true、`errors` 空、id/schema 匹配 | `devtools/verify_apk_smoke.py`（契约 §4）+ `validate_port.check_inv6_smoke` | 缺证据 / 任一判据 false ⇒ `inv6-smoke` FAIL；`smoke=optional` 时 SKIP |

闸的三种用法（互补，不是三选一）：

1. **构建前声明自洽**：`python batch/selftest_compat.py` —— 纯标准库，构造**临时 port 目录**
   覆盖六条不变量的正例/负例；其中「对账用例」会把同一临时 port 喂给官方 `compat_model`，
   两边结论必须一致（防自检自欺）。不跑 gradle、不碰真实 `ports/`。
2. **逐 port 声明 + 真实产物对账**：`python batch/validate_port.py --port <id>`（或 `--all`）。
   这是**后置闸**：它读 `out/<id>/build-result.json`、APK 内 manifest/engine-profile，判「声明与真实产物一致」；
   `WARN` 默认不判红，收口用 `--strict` 把 WARN 升 FAIL。退出码 0/1/2。
3. **全链路回归**：`python devtools/compat_regression.py --ids <id1,id2>` ——
   validate_port → build_all --dry-run →（可选 `--compile` 真出包 / `--smoke` 冒烟）。
   过渡期规则见 `docs/compat-regression.md` §2.1：`build_all` 还没消费 `compat.yaml` 时记
   `TODO`（不判红），接线后自动变硬闸。

构建侧的另外两道闸（都失败即停）：

- **allowlist 相等闸**：erbcc `Main.kt:566-601` —— `strict` 不收清单；`compat` 档下
  `unexpected` 与 `stale` 都退 1，且 stale 分「源文件不在语料根（包没复制进来）」与
  「清单已过期（源已修好/行号漂移）」两桶打印，因为修法相反。
- **degraded 出包闸**：`pack_release.report_degraded_corpus`（`devtools/pack_release.py:1562-1596`）
  —— 随包 `manifest.txt` 有 `degraded-slices` 段时，没带 `--allow-degraded-corpus` 就拒绝出包；
  只有「不许改源的第三方口上 + 原版同拒」在册才允许带。

---

## 7. 给新游戏做适配：操作顺序

以 `<游戏根基址>/<新游戏>`（通过 `--game-root-base <游戏根基址>` 指定）为例（每一步都可以在无 gradle 下先跑只读/干跑）：

**第 1 步 分诊（只读）**

```bat
python batch/scan_game.py C:\game\<新游戏> --triage --probe-exe
python batch/scan_game.py C:\game\<新游戏> --preflight        :: 批量体检（读 games.tsv）
```

先拿到 A 类结论（A1/A2/A3/A4）与失败清单，**不要先写补丁**：A4 项写补丁等于给「净不可修」造伪证。

**第 2 步 建身份**

- `ports/<id>/profile.json`：包名/显示名/加载页文案（照隔壁 port 抄形状，id 与目录名一致）；
- `ports/<id>/engine.config.json`：从 `ENGINE_PROFILES` 三键里选（先按 `engine_try` 首档）；
- `batch/games.tsv` 加一行（id / game_root / app_label / application_id / engine_try / status / notes）。

**第 3 步 先跑 strict 编译**，确认失败面到底在哪一层。典型读数格式：
「N 文件 / M 切片 / 失败 K / 解析失败 L」；K>0 且都是未定义符号 ⇒ 看 A2/A1；K>0 且是「无法识别语法」⇒ 看 A4/A3。

**第 4 步 按 §2 拍层**

- A2 ⇒ 写 `compat/erb/<名>.ERB`（纯 ERB，语义按原版引擎反编译锚；akumamaid 是模板）；
- A3 ⇒ 改 `Kotera/specs/engine-profiles.input.yaml` 的能力/档位事实并重生成，**不在 port 里绕**；
- 语料缺陷且有锚 ⇒ `compat/patches/<名>.patch`（见第 5 步）；
- A4 / 无锚 ⇒ 只能 allowlist 或 `FAIL:A4`（见第 6 步）。

**第 5 步 写 compat.yaml**（strict 也要写，空声明也是声明；模板见 §4.3 eraMaouEx）。
写补丁时的自检顺序（与官方模型同口径）：

1. 从 pristine 语料复制一份 scratch，用 `git diff --no-index` 或编辑器生成 unified diff；
2. 只写必要 hunk，**不搜偏移**：`@@ -行号,行数 +行号,行数 @@@B§ 必须落在原文件真实行号上；
3. 用官方模型预演（无 gradle）：`python batch/validate_port.py --port <id>` 看 `inv2/inv3` 行；
4. `files` 必须与补丁实际触碰逐条相等（多、少、改名都判错）；`files` 路径相对 **ERB 根**；
5. 补丁反向应用必须逐字节还原 pristine（官方预演会验，不要自己删这步）。

**第 6 步 allowlist（最后手段）**——三条同时成立才准登记：
① 语料不许改源；② 原版同拒（给 C# 锚，例：akumamaid 的 `GameData/IdentifierDictionary.cs:389-394`）；
③ 玩家主路径不经过该切片（或原版本来就不可用）。清单格式 = `文件:行号`（相对 ERB 根，**0 基行索引
= 1 基行号 − 1**），必须与当次编译失败集合**逐条相等**；多一条/少一条 erbcc 都退 1。

**第 7 步 验证顺序**（先便宜后贵，前一步绿再下一步）：

```bat
python batch/selftest_compat.py --only I1          :: 声明自洽（全量也只要约 1 秒）
python batch/validate_port.py --port <id>          :: 声明 + 真实产物对账（WARN 可暂留）
python batch/build_all.py --dry-run --only <id>    :: 命令形状/前置检查（不写盘、不编译）
python batch/build_all.py --only <id>              :: 真出包（占 build slot，别并发）
python devtools/verify_apk_smoke.py --apk out\<id>\<...>.apk --json-out out\<id>\verify-smoke.json
python devtools/compat_regression.py --ids <id> [--compile] [--smoke]
```

**第 8 步 写证据**：`ports/<id>/NOTES.md` 记「玩家感知 / 结论 / C# 锚 / 已知降级逐条 /
验收读数（时间戳 + sha + 字节数均从证据复述，不手抄估计值）」。数值一律回指
`out/<id>/build-result.json`、`compat.txt`、`manifest.txt`，禁止只写「已通过」。

---

## 8. 禁止事项（红线）

1. **禁止按游戏 id 写分支**（Python / Kotlin / Gradle 都算）：差异必须是 `ports/<id>/` 下的数据；
   出现 `if port_id == "rorona"` 之类的代码即回炉。
2. **禁止改原语料**（`<游戏根基址>` 只读）：补丁/补层只进 staging；I5 哈希闸就是查这个。
3. **禁止 fuzz>0 的补丁**：靠上下文模糊命中的补丁在语料升级后会静默错位；必须精确行号。
4. **禁止无锚补丁 / 无 reason 补丁**：确实无锚写 `TODO(verify)` 并登记卡点，不许用「有意近似」带过。
5. **禁止把 allowlist 当创可贴**：没有「原版同拒 + 不许改源」证据的失败不许登记降级。
6. **禁止把引擎缺陷塞进 port**：判例 eraMaouEx —— 括号形参是 Kotera 装载器 bug，修在引擎层，port 保持空声明；
   反过来「先加 shim 让错误不再报」也禁止（契约 §0 三层分离的本意）。
7. **禁止新文件落在旧布局** `ports/<id>/compat/` 根下：目标位置是 `compat/erb/`（旧位置只做兼容扫描）。
8. **禁止手改出包证据**（`out/<id>/*.json`、`manifest.txt`、`build-result.json`）：
   证据只能由流水线生成；要改就重出。
9. **禁止绕开闸**：不要为了「先出包」而跳过 `validate_port` / `--allow-degraded-corpus` 的判据，
   也不许改阈值/加 `@Suppress` 式豁免（闸红就修数据或修语义）。
10. **禁止把游戏数据/APK/out 提交进仓**：`.gitignore` 已盖（`out/`、`*.erbc` 等）；
    port 里只放可公开的声明/补丁/纯 ERB 补层。

---

## 9. 现状与接线（2026-12-01T23:5x 实测，判断以命令回读为准）

| 模块 | 状态 | 回读命令 |
|---|---|---|
| `batch/compat_model.py` | **已落地**（lane-21）：compat.yaml 唯一语义层（解析/校验/staging/补丁预演） | `python -c "import sys;sys.path.insert(0,'batch');import compat_model;print('ok')"` |
| `batch/validate_port.py` | **已落地**（lane-21）：契约 §2 六条不变量的**后置**闸（读 build-result/APK） | `python batch/validate_port.py --all` |
| `ports/<id>/compat.yaml` | **14/15 已声明**，只剩 eramegaten 1 款 legacy（FAIL:A4，无 compat.yaml）走默认空 manifest | `python batch/validate_port.py --all` 的 inv0 行 |
| `compat/erb/` 迁移 | akumamaid 已迁完（1 个目录）；当前无其他补层 | `python batch/validate_port.py --port akumamaid` |
| `compat/patches/` | **已落地**：在册补丁 **9 份**（eratohoymaem 8 份 + rorona 1 份），每份都带 `文件:行号` 锚跑过 inv2/inv3 | `Get-ChildItem ports/*/compat/patches` |
| `batch/build_all.py` 消费 compat.yaml | **已落地（lane-21 收尾，2026-12-09 回读）**：import `compat_model`，按 manifest 跑 stage→erb→patches 五段，dry-run 与真出包同一份 manifest 口径 | `python batch/build_all.py --dry-run --only akumamaid`（打印补层/补丁/staging 实际条目） |
| `devtools/verify_apk_smoke.py` | **已落地**（lane-24）：契约 §4 统一验证接口 | `python devtools/verify_apk_smoke.py --help` |
| `devtools/compat_regression.py` | **已落地**（lane-26）：validate → dry-run →（可选）compile/smoke 回归闸 | `python devtools/compat_regression.py --ids akumamaid` |
| `batch/selftest_compat.py` | **本 lane 已落地**：六条不变量负例/正例 + 与官方模型对账 | `python batch/selftest_compat.py` |

实测快照（同一时点）：

- `validate_port.py --all`：15 款 → **compat.yaml 已声明 14 / legacy 1；FAIL 0；WARN 1**
  （2026-12-10 声明闸收口回读：唯一 WARN 是 eramegaten 的 legacy `inv5-pristine`「未出包 ⇒ 无源哈希记录」，
  属预期；历史快照曾是「已声明 10 / legacy 5；WARN 15」，其 WARN 面 I5+I6 已随重出与冒烟证据闭合）。
- `compat_regression.py --ids akumamaid`：`validate=PASS / dry_run=PASS`（2026-12-10 回读：
  validate 3997ms、dry_run 400ms；汇总「1 款 —— PASS 1 / PASS(TODO) 0 / FAIL 0」）——
  接线前的 `dry_run=TODO` 是「build_all 未消费 compat.yaml」的过渡态，现已变硬闸。
- akumamaid 既有 PASS 读数（`out/akumamaid/build-result.json`，只复述不重算）：
  `engine_profile=v24_1824`、`compat_files=["COMPAT_TR.ERB"]`、`degraded_slices=11`、
  `version=1.0.2+3`、`apk_bytes=112,254,252`、sha256 `3158f4cb…`。
  （2026-12-09 重出后现值为 `version=1.0.6+7`、`apk_bytes=112,412,856`、sha256 `942f21d1…`，
  以 `out/MANIFEST.tsv` 为准；本行历史读数仅供对账。）
- eraMaouEx 既有 PASS 读数（`batch/games.tsv` notes）：strict、无 compat/allowlist、degraded 0，
  327 文件 / 2172 切片 / 失败 0；`1.0.1+2`、44,251,527 B、sha256 `4b2913e4…`
  （本批重出后现值 `1.0.2+3`、42.3 MB / 44,321,191 B、sha256 `18ff9350…`）。

**接线清单**（原「接线待办」，逐条回读后收口；**已落地 = lane-21 收尾，2026-12-09 回读**）：

1. **已落地**：`build_all.py` 已接线 `compat_model`——按 manifest 决定 staging/overlay/patches/allowlist，
   跑 stage→erb→patches 五段，并在 `out/<id>/compat.txt` 里记补丁与源哈希。
   回读：`python batch/build_all.py --dry-run --only eratohoymaem`（补层 0 / 补丁 8 / 源哈希有值）。
2. **已落地**：在册补丁 **9 份**（eratohoymaem 8 份 + rorona 1 份），均按 §4.2 登记
   `expected_removed_failures`，`anchor` 一律 `文件:行号` 形态（无空串、无裸 TODO）。
   回读：`python batch/validate_port.py --port eratohoymaem`（inv2 fuzz=0 + inv3 reason/anchor 全 PASS）。
3. **部分落地**：`inv5-pristine` 已在 **14 款** PASS（14 个已声明端口全部与出包记录 `source_corpus_sha256` 对上；
   只剩 eramegaten 无出包印章、属 legacy 预期 WARN）；`inv6-smoke` 由 lane-24 的 `devtools/verify_apk_smoke.py` 覆盖已出包包体。
   **仍未完成**：新补丁 / 新档位落盘后要重出并再回读一次 `inv5`-`inv6` 收口，以及 `--strict` 全绿（当前 1 条 legacy WARN 仍在）。

### 9.1 复测补记（2026-12-02T12:5x+08:00 lane-31，命令回读，覆盖上文过时快照）

上文 §9 的快照是 2026-12-01T23:5x 的旧值；下列是本次实跑读数，**只更新被实测推翻的几条**，
其余历史读数仍按原文保留（本文数字一律不作基线，判断以 §9 命令为准）。

- `python batch/selftest_compat.py`：**36/36 PASS**（正例 9 / 负例 27，跳过 0），exit 0；
  对账用例启用（官方 `compat_model` 与本闸结论一致）。
- `python batch/validate_port.py --port akumamaid,eraav`：两款均 **exit 0、结论 WARN
  （各 6 PASS / 0 FAIL / 1 WARN / 0 SKIP）**。akumamaid 印章 `v24_1824`（build-result.json）、
  allowlist 11 条 == APK degraded 11 条、`inv6-smoke` PASS；eraav 印章 `em_ee_1824_v22`
  （APK `assets/engine-profile.json`）、strict 无 degraded-slices、`inv6-smoke` PASS。
- **修正 §9 的 WARN 面**：上文「I6 尚无冒烟证据（WARN 15）」已过时——这两款 `inv6-smoke`
  实测 PASS（10 款 PASS 包全量冒烟证据见 `out/<id>/verify-smoke.json`，lane-27）；
  两款剩余唯一 WARN 都是 `inv5-pristine`（旧包未记录源哈希），须按新流水线重出后闭合。
- **修正 §4.2 的「在册补丁 0 份」提示**：该句描述的是 2026-12-01 快照；首份
  rorona 声明式补丁由并行 lane 处理，落盘后按 §4.2 字段登记并回读 `inv2/inv3`，不要据此文
  断言当下补丁数。
- **2026-12-10 声明闸收口补记**：本节 9.1 的读数一律为 2026-12-02 历史值；7 款档位声明
  （eraav / erafl / erainschool / erakancolle / eraocg2 / erasqc / eratohoreverse）已按
  `out/<id>/build-result.json` 的 `engine_profile` 实测印章同步，旧读数（如 eraav 记 `em_ee_1824_v22`）
  以 §9 表与 `archive/PACK-REPORT.md` 的档位变化表（历史批次）为准。

---

## 10. 证据索引（本文引用到的锚）

| 主题 | 位置 |
|---|---|
| 契约正本 | 本文 §1–§8（自包含权威正文） |
| 分诊 A 类 / 优先级 | `batch/scan_game.py:21-24, 496-536` |
| compat.yaml 语义层 | `batch/compat_model.py`（load 1205、stage 844、补丁预演 758、digest 546、档位表 87） |
| 六条不变量闸 | `batch/validate_port.py`（validate_one 575-622、inv2 322-343、inv3 346-375） |
| allowlist 逐条相等闸 | `Kotera/tools/erbcc/src/main/kotlin/com/eratw/port/erbcc/Main.kt:566-601` |
| degraded 出包闸 | `devtools/pack_release.py:1562-1596` |
| 冒烟验证接口（契约 §4） | `devtools/verify_apk_smoke.py` |
| 回归闸 | `devtools/compat_regression.py` + `docs/compat-regression.md` |
| 例：原生扩展层 | `ports/akumamaid/NOTES.md` §2/§3/§5；`compat/erb/COMPAT_TR.ERB` |
| 例：引擎层修复 | `reference/emuera-skia-4.981/.../ErbLoader.cs:610` 对锚；`batch/games.tsv` eraMaouEx 行 |
| 例：allowlist 纪律 | `ports/akumamaid/parse-allowlist.tsv` 头部注释（11 条、行号口径、原版同拒锚） |
