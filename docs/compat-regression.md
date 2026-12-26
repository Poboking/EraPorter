# 兼容回归闸（compat_regression.py）

> **跨机器运行注意（2026-12-26 实测）**：`validate` 与 `dry_run` 阶段默认会解析真实游戏根（默认 `C:\game`，可用 `--game-root-base` 指定自己的目录），游戏目录不存在时会直接报 `inv5-pristine` / `游戏根不存在`。`--compile` 真出包还要求共享构建槽脚本存在（请传 `--slot-script` 或设 `COMPAT_BUILD_SLOT`），且 `--compile` 限定 `--ids` 恰好一款。


> 归属：B3 架构实施 lane-26。实现：`devtools/compat_regression.py`。语义依据：
> [COMPAT-ARCH.md](COMPAT-ARCH.md)（本仓自包含契约正文，§2–§6 不变量、流水线与验证接口）。

## 1. 解决什么问题

契约要求 **所有 port 走同一条 build_all 流水线**、游戏差异只落在 `ports/<id>/` 的数据里。
在 15 款 port、多个 lane 并发改接口的过渡期，最容易出现的回归是「某个 port 的补层/staging/引擎档/出包命令
被悄悄改坏，但只体现在某次真出包里」。本工具把这条流水线变成**一条命令级回归闸**：一次调用对每个 port
逐阶段验证并产出机器可读 JSON + 人读 MD，可用于：

- 收口前全量矩阵（`validate + dry-run`，~10 秒，不占 build slot）；
- 单款真出包回归（`--ids <id> --compile`，自动抢共享 build slot）；
- 出包产物冒烟（`--smoke`，接 lane-24 的 `verify_apk_smoke.py`）；
- CI/收口判据（`--strict` 把 TODO 也判失败）。

## 2. 阶段矩阵

| 阶段 | 触发 | 做什么 | 失败判据 |
|---|---|---|---|
| `validate` | 总是 | 调 `batch/validate_port.py`（lane-21 落点；工具同时探测 `devtools/validate_port.py`，契约 §2 六条不变量） | 退出码非 0；接口不存在记 TODO |
| `dry_run` | 总是 | 调 `batch/build_all.py --dry-run --only <id>` 并做结构校验 | 退出码非 0 / 命令形状校验失败 |
| `compile` | `--compile` | 抢 build slot → 真跑 `build_all.py --only <id>` → 读 `out/<id>/build-result.json` | build-result 非 PASS 或退出码非 0 |
| `smoke` | `--smoke` | 调 `devtools/verify_apk_smoke.py --apk <apk> --json-out <json>`（lane-24，契约 §4） | 退出码非 0 或 `load_ok=false` |

状态词表：`PASS` / `FAIL` / `TODO`（契约接口未就绪，不阻塞）/ `SKIP` / `NOT_RUN`。
port 结论：`FAIL`（任一阶段 FAIL）/ `PASS(TODO)`（无 FAIL 但有 TODO）/ `PASS`。

### 2.1 过渡态规则（重要）

契约目标态 `compat.yaml` 由 lane-22 落到 `ports/<id>/`，`build_all.py` 由 lane-21 接消费。
补齐前会出现「`compat.yaml` 声明了补层，但 dry-run 仍写『补层：无』」的过渡态。判定按 **`build_all.py` 是否已消费 `compat.yaml`** 自动区分：

- build_all 源码里还没有 `compat.yaml`（未接线）⇒ 该检查记 **TODO**，不判红；
- build_all 已消费 `compat.yaml` 却仍不 staging ⇒ 记 **FAIL**（真回归：补层丢了）。

这样过渡期不会误伤，接线完成后自动变成硬闸。

## 3. dry-run 结构校验项

`analyze_dry_run()` 对 build_all 输出逐条核对（失败才带 detail）：

| 检查 | 内容 |
|---|---|
| `port_section` | 输出含 `[<id>]` 段 |
| `no_fail_lines` | 无 `[FAIL]` 前置问题行 |
| `engine_profiles` | 档位顺序与 `batch/games.tsv` 的 `engine_try` 逐字一致 |
| `compile_command` | 含 `:tools:erbcc:compileCorpus` 与 `-PeratwForeignCorpus=1` |
| `pack_command` | 含 `pack_release.py` 与 `--foreign-corpus` |
| `profile_binding` | `--shell-profile` 确实绑到 `ports/<id>/profile.json` |
| `corpus_path` | 编译命令带 `ERATW_CORPUS=` |
| `engine_profile_declared` | `compat.yaml` 的 `engine.profile` 在 `engine.try` 里 |
| `compat_staging` | 声明了 erb/patch 补层 ⇒ 必须出现「构建期副本」；无声明 ⇒ 不许出现（零变化） |
| `allowlist_mode` | 声明了 `allowlist.file` ⇒ dry-run 必须走「容错档」 |

## 4. 用法

```bash
cd EraPorter

# 全量矩阵（validate + dry-run，默认；~10s，不占 slot）
python devtools/compat_regression.py

# 只跑指定 port（顺序按参数）
python devtools/compat_regression.py --ids akumamaid,eraav

# 单款真出包 + 冒烟（自动抢/放共享 build slot）
python devtools/compat_regression.py --ids eraav --compile --smoke

# CI/收口：TODO 也算失败
python devtools/compat_regression.py --strict

# 报告落固定路径（缺省 out/compat-regression/report.{json,md}，out/ 已 gitignore）
python devtools/compat_regression.py --json-out out/compat-regression/matrix.json \
    --md-out out/compat-regression/matrix.md
```

### 4.1 常用参数

| 参数 | 说明 |
|---|---|
| `--ids ID1,ID2` | 端口子集；确切存在 `batch/games.tsv` 里，未知 id 直接 exit 2 |
| `--compile` | 真出包；**必须 **`--ids` **且恰好一款**，否则 exit 2 |
| `--smoke` | 接 lane-24 冒烟；APK 取本次 compile 产物，否则 `out/<id>/` 既有产物 |
| `--strict` | TODO/NOT_RUN 也判失败（CI 用；平时过渡态不判红） |
| `--games-file / --game-root-base / --out-root` | 透传 build_all 同名参数 |
| `--validate-script / --smoke-script` | 覆盖契约接口路径（联调/自测用） |
| `--slot-script / --slot-name / --slot-timeout` | 共享 build slot（优先取 `$COMPAT_BUILD_SLOT`；未设时回退历史默认路径。跨机器使用请显式指定 `--slot-script`） |
| `--compile-timeout / --dry-run-timeout / --validate-timeout / --smoke-timeout` | 各阶段超时 |

## 5. 报告

JSON（schema 1）：

```text
{
  "schema": 1, "tool": "compat_regression", "generated_at": "...",
  "repo": "...", "repo_head": "<git7>", "kotera_pin": "<git7>", "dirty": true,
  "mode": {"compile": false, "smoke": false, "strict": false},
  "stages_requested": ["validate", "dry_run"],
  "ports": [{
    "id": "eraav", "engine_try": ["v24_1824", "..."], "status": "PASS(TODO)",
    "stages": {
      "validate": {"status": "TODO", "reason": "...", "duration_ms": 0},
      "dry_run":  {"status": "PASS", "reason": "", "duration_ms": 140,
                   "evidence": {"command": "...", "exit": 0,
                                "build_all_wired": false, "compat_yaml": null,
                                "checks": [{"name": "engine_profiles", "ok": true,
                                            "detail": "", "severity": "fail"}]}}
    }
  }],
  "summary": {"ports": 15, "pass": 0, "pass_todo": 15, "fail": 0, "stages": {...}},
  "ok": true
}
```

MD 报告含：环境头（仓根/HEAD/Kotera pin/dirty）、阶段矩阵表、失败明细、TODO 清单、提示、
逐 port 阶段证据（命令/exit/checks/build-result/冒烟字段）。

## 6. 退出码

| 码 | 含义 |
|---|---|
| `0` | 无 FAIL（TODO 不算，除非 `--strict`） |
| `1` | 有 FAIL（`--strict` 时 TODO/NOT_RUN 也算） |
| `2` | 参数/环境不满足（未知 id、`--compile` 非单款、缺 slot 脚本、非 EraPorter 仓根等） |

## 7. 接口约定

### 7.1 lane-21：`validate_port.py`（契约 §2）

本工具按顺序探测 `batch/validate_port.py`（lane-21 实际落点）→ `devtools/validate_port.py`；
用 `--help` 自动探测 CLI：优先 `--port / --id / --ids / --only`，都没有则退回位置参数；
若 `--help` 里有 `--json-out` 则追加该参数，并从 JSON 里取本 port 的 `status` 与逐条
`inv0..inv6` 明细进证据（WARN 进报告「提示」但不判红）。`--strict` 模式下若校验器支持
`--strict` 也会透传（WARN 升 FAIL，收口最终闸口径）。**退出码 0 = 通过**，非 0 即该 port 校验 FAIL。

```text
python batch/validate_port.py --port <id> [--json-out <path>] [--strict]   # exit 0 = 无 FAIL
```

### 7.2 lane-22：`ports/<id>/compat.yaml`

本工具不解析 YAML 库（只用标准库），按行的轻量解析取 `engine.profile`、`compat.erb[]` 条数、
`compat.patches[].path` 条数、`allowlist.file`。要求这些键保持契约 §2 的形状
（`compat.erb: [..]` 同行内联列表；`compat.patches:` 下每条 `- path: ...`）。

### 7.3 lane-24：`devtools/verify_apk_smoke.py`（契约 §4）

固定接口，工具直接调用：

```text
python devtools/verify_apk_smoke.py --apk <path> --json-out <path>   # exit 0 = pass
```

JSON 期望字段：`schema id apk sha256 load_ok config_ok probe_ok errors[] duration_ms`。
`--help` 里没有 `--apk` 记 TODO（接口形状不符，不误判 FAIL）。

## 8. 纪律与边界

- **不碰 ports 数据**：只读 `ports/<id>/` 的 compat.yaml/profile/allowlist，不写；
- **不改 `batch/build_all.py` / `validate_port.py`**：只调用它们的 CLI；
- **gradle 前必抢共享 build slot**：`--compile` 自行 acquire/release（`finally` 保证释放），
  不提供绕过开关；
- 报告只写 `out/`（已 gitignore），不污染仓；
- 不 commit / push。

## 9. 已知限制 / TODO

- ~~`validate` 阶段依赖 lane-21 落地~~ → **已落地**（lane-21 / lane-24 收尾，2026-12-09 回读）：
  `validate` 直接调 `batch/validate_port.py --all`，六条不变量全量矩阵已为实测值，
  不再是 `PASS(TODO)`；`smoke` 直接调 `devtools/verify_apk_smoke.py`，
  无 APK 的款（legacy / 未出包）按 `SKIP`/`WARN pending` 记，不再整体 TODO。
- `compat.yaml` 解析是行级轻量实现：若 schema 未来改成 flow 风格（`compat: {...}`）需同步扩展。
- `--compile` 的真出包路径依赖本机 Kotera 工具链与 `C:/game` 语料（离线环境只能跑 validate/dry-run 两段）；离线自测见 STATE 记录。
- `--compile` 一次只允许一款（`--ids` 必须恰好一个），且必须先抢共享 build slot（`build_slot.py acquire`，`finally` 释放）：与其它 gradle 构建并行会互相拖慢数倍。
