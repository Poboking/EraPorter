# ports/ —— 每游戏兼容声明速查

> 语义权威与契约正文：[docs/COMPAT-ARCH.md](../docs/COMPAT-ARCH.md)（本仓自包含的唯一权威契约与实施手册）；逐游戏实时矩阵见 [docs/compatibility.md](../docs/compatibility.md)。
> 本文只是**目录与字段速查 + 真实例子 + 踩坑清单**；数值不应当基线，判断一律回读命令（见文末）。

## 1. 目录与字段速查

每个游戏一个目录 `ports/<id>/`，id 必须等于目录名、等于 `compat.yaml.id`：

| 文件 | 作用 | 必填? |
|---|---|---|
| `profile.json` | 应用身份（包名/显示名/加载页文案/tutorialMode），保持现状 | 现状保留 |
| `engine.config.json` | 引擎档三键（`schema`/`engine`/`version`），是 `engine.profile` 的投影；**印章不一致会 WARN/FAIL**（见 §3） | 现状保留 |
| `compat.yaml` | 唯一兼容声明（schema v1）：归层裁决 + 补层 + 补丁 + allowlist + smoke 要求 | 目标态必填（缺了走 legacy 默认空 manifest，仅过渡兼容） |
| `compat/erb/*.ERB` | 原生扩展层补层：同名覆盖语料文件、新名追加；**只进 staging** | 无则省略 |
| `compat/patches/*.patch` | 语料缺陷层补丁：unified diff、**fuzz 必须 0**、只改既有文件；**只进 staging** | 无则省略 |
| `parse-allowlist.tsv` | 降级切片清单，由 `compat.yaml.allowlist.file` 引用；**缺省即 strict 档** | 无则省略 |
| `NOTES.md` | 人读说明：玩家感知 / 结论 / C# 锚 / 降级逐条 / 验收读数（回指证据） | 建议 |

`compat.yaml` 字段（完整规则见 COMPAT-ARCH.md §4）：

| 字段 | 含义 / 口径 |
|---|---|
| `schema` | 只能是 `1` |
| `id` | = 端口目录名 |
| `engine.profile` | 首选档；必须在已知档位表；**与实际出包印章一致**（印章权威顺序：build-result.json → APK `assets/engine-profile.json` → MANIFEST.tsv） |
| `engine.try` | 回退顺序，元素都在已知档位表；契约建议 profile 排首，实际闸只要求 profile **在列表中**（不在则告警） |
| `compat.erb` | 文件名相对 `compat/erb/`（不是 `compat/` 根）；文件必须存在 |
| `compat.patches[]` | `path`（相对 `compat/patches/`）+ `reason` + `anchor`（或 `TODO(verify)`）+ `files`（相对 **ERB 根**，与补丁实际触碰逐条相等）+ `scope`（debug/runtime/mixed）+ `expected_removed_failures` |
| `allowlist.file` | 相对 port 目录；**缺省 = strict 档**（失败集合必须为空） |
| `verification.smoke` | `required`（默认）/ `optional`；required 时缺冒烟证据或任判据 false 判红 |

流水线是 **payload-gated**：只有声明了补层或补丁才镜像语料到 staging；无 payload 的 port 直接用原语料根。
五段 = stage+补层+打补丁 → compile → pack → verify → 记账；任一段失败即停（详见 COMPAT-ARCH.md §5）。

## 2. 两个真实例子（逐字取自仓内）

### 2.1 akumamaid —— 原生扩展层（erb）+ allowlist

`ports/akumamaid/compat.yaml`：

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

要点：

- `COMPAT_TR.ERB`（6,485 B）复刻随包引擎 `Emuera-Anchor.exe` 的原生表达式函数 `TR_NAME`，物理位置 `ports/akumamaid/compat/erb/COMPAT_TR.ERB`（旧布局 `compat/COMPAT_TR.ERB` 已迁移，别再写回去）。
- `parse-allowlist.tsv` 在册 11 条，全是 `SYSTEM/SYSTEM_DEBUG.ERB` 的 `@DEBUG_FLAG` 隐藏调试面（原版同拒，锚 `GameData/IdentifierDictionary.cs:389-394`）；因此走 compat 档并记 degraded=11。
- 实测（2026-12-02）：印章 `v24_1824`（out/akumamaid/build-result.json）；allowlist 11 条 == APK degraded 11 条；inv6-smoke PASS；仅 inv5-pristine WARN（旧包未记录源哈希）。

### 2.2 eraav —— strict，零补层零补丁零 payload

`ports/eraav/compat.yaml`：

```yaml
schema: 1
id: eraav
engine:
  profile: em_ee_1824_v22
  try: [v24_1824, em_ee_1824_v22, snake_4981]
compat:
  erb: []
  patches: []
verification:
  smoke: required
```

要点：

- 无 `compat/` 子目录、无 allowlist、无 payload ⇒ 直接用原语料根，strict 编译。
- `engine.profile=em_ee_1824_v22` 虽在 try 列表里排第二，仍合法（闸只要求 profile ∈ try）。
- 实测（2026-12-02）：印章 `em_ee_1824_v22` 来自 APK `assets/engine-profile.json`；APK manifest 无 degraded-slices 段，strict 档吻合；inv6-smoke PASS；仅 inv5-pristine WARN。

## 3. 常见错误（对照实测闸）

| # | 症状 | 原因 | 修法 |
|---|---|---|---|
| 1 | 补层不生效，或出现迁移 warning / 「未声明的 ERB 只告警」 | 把补层写在旧布局 `ports/<id>/compat/XXX.ERB`，而 `compat.yaml` 声明的是 `compat/erb/XXX.ERB`（或反之）；两处都放更糟 | 文件放 `compat/erb/`，`compat.erb` 写文件名（相对该目录）；同一 port 只留一份 |
| 2 | `inv2-patches FAIL`：补丁不可应用 / 上下文不匹配 | 靠上下文模糊命中的补丁（fuzz>0）、行号漂移到 `@@` 不真实、或改了 `files` 未声明的文件 | 从 pristine 复制 scratch 生成 unified diff，hunk 行号落在真实行号（fuzz=0），`files` 与触碰集合逐条相等，反向应用逐字节还原；无锚写 `TODO(verify)` 但必须有 reason |
| 3 | erbcc 退 1：「容错清单外的失败」/「容错清单已过期」/「源文件不在语料根」 | allowlist 与当次编译失败集合不相等（多一条 stale 或少一条 unexpected）；strict 档（无 allowlist）却出现失败 | 清单格式 `文件:行号`（相对 ERB 根，0 基 = 1 基行号−1）；逐条相等，多/少都退 1；strict 档必须失败为空。别把 allowlist 当创可贴（须「原版同拒 + 不许改源」证据） |
| 4 | `inv1-engine FAIL/WARN`：engine.config.json 与印章不符 | `engine.profile` 与实际出包印章不一致（FAIL）；有印章但 `engine.config.json` 反推档位陈旧（WARN，不阻断）；无印章且与 config 不符（FAIL） | 以印章为准：改 `compat.yaml.engine.profile` 到印章值；config 陈旧要同步修 `schema/engine/version`；印章权威顺序见 §1 表 |

## 4. 验证入口（先便宜后贵）

> **环境要求**：① 与矩阵文档检查不碰真实语料，任何机器（含 CI）可跑；② 和 ③ 需要本机自备真实游戏目录，非默认位置时加 `--game-root-base <游戏根基址>`（`validate_port` 与 `compat_regression` 都支持该参数）。③ 若加 `--compile` 真出包，还需通过 `--slot-script` 或环境变量 `COMPAT_BUILD_SLOT` 指定可用的构建槽位脚本，否则会在抢槽阶段退出。

```bat
:: ① 声明自洽：纯标准库、临时目录、不跑 gradle、不碰真实 ports/
python batch/selftest_compat.py
python batch/gen_compatibility_doc.py --check

:: ② 逐 port 声明 + 真实产物对账（后置闸，WARN 默认不判红）
python batch/validate_port.py --port akumamaid,eraav
python batch/validate_port.py --all
python batch/validate_port.py --port <id> --strict   :: 收口：WARN 升 FAIL

:: ③ 全链路回归（可选）
python devtools/compat_regression.py --ids <id> [--compile] [--smoke]
```

2026-12-02 实测基线：`selftest_compat.py` **38/38 PASS, exit 0**（2026-12-26 复测一致）；
`validate_port.py --port akumamaid,eraav` 两款均 **exit 0 / WARN（各 6 PASS / 1 WARN inv5-pristine）**，
即除旧包源哈希外全绿。更多细节与六条不变量判据见 [docs/COMPAT-ARCH.md](../docs/COMPAT-ARCH.md) §6。
