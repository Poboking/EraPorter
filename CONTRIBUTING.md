# 参与 EraPorter 贡献

EraPorter 是 `eratw-pocket` 的**冻结 fork**，用于把多款 ERA 游戏批量打成各自独立包名的安卓 APK，并附带面向个人自打包的 EraPorter Studio。本文说明在这份「冻结」口径下，什么 PR 受欢迎、如何为新游戏做适配声明、提交前要跑哪些自检。

契约正本与操作手册见 [docs/COMPAT-ARCH.md](docs/COMPAT-ARCH.md)，字段速查见 [ports/README.md](ports/README.md)。

## 1. 什么改动适合提进来

本仓「冻结」的意思是**不追上游 `eratw-pocket` / `Kotera` 主线、不随意换引擎 pin、不做长期功能演进**（详见 [FROZEN.md](FROZEN.md)）。

- **欢迎直接提 PR**：
  - 批量出包链（`batch/`、`ports/` 声明解析）或 EraPorter Studio 的确定性 bug 修复；
  - 已收录端口在**不换引擎子模块 pin** 前提下的语料补丁、补层或降级清单修正；
  - 文档、自检脚本修正。
- **先开 Issue 讨论再动手**：
  - 新增一款尚未在册的 ERA 游戏（用「新游戏移植讨论」模板贴初步扫描结果）；
  - 调整公共流水线步骤、`compat.yaml` schema 或跨模块接口。
- **不会收的改动**：
  - 在 Python / Kotlin 代码里按具体游戏 `id` 写 `if` 分支（游戏差异只允许落在 `ports/<id>/` 数据里）；
  - 用降级清单或补丁掩盖引擎本身的问题、让编译器「报错变少但行为错了」；
  - 直接修改用户的原始游戏目录语料，或把第三方游戏脚本、图片、存档提交进 Git 仓。

## 2. 加一款新游戏：标准路径

所有步骤的详细字段和真实例子见 [docs/COMPAT-ARCH.md](docs/COMPAT-ARCH.md) §3–§4 与 §7，最小骨架如下：

1. **准备干净的游戏源目录**：放在你自己的目录下（例如 `<游戏根基址>/MyGame`），确保它能在 PC 原版对应引擎上启动。仓库 `games.tsv` 的 `game_root` 写相对路径或绝对路径均可。
2. **只读扫描**：
   ```bash
   python batch/scan_game.py <游戏根路径>
   ```
3. **选引擎档**：根据原版 exe 族选择 `v24_1824`、`em_ee_1824_v22` 或 `snake_4981`（三档差异与 `engine_try` 回退顺序见 [README 引擎档一节](README.md)）。能用 vanilla `v24_1824` 跑通的优先 `v24_1824`，不要一上来就用蛇版兜底掩盖命令面差异。
4. **建 `ports/<id>/` 声明目录**（`id` 必须与目录名、`compat.yaml` 的 `id`、`batch/games.tsv` 的 `id` 一致）：
   - `profile.json`：包名、显示名等应用身份（包名三方一致：`profile.json` ↔ `games.tsv` ↔ APK 实测包名）；
   - `engine.config.json`：`{"schema":1,"engine":"...","version":"..."}`，必须与 `compat.yaml` 的 `engine.profile` 对应；
   - `compat.yaml`：按需声明 `compat.erb`（原生扩展/补层 ERB/ERH）、`compat.patches`（语料缺陷 unified diff）和 `allowlist`。
5. **三层职责分清楚，别混用**：
   - **原生函数层**（PC 定制 exe 有、Emuera 标准函数表没有的函数，如第三方宿主原生扩展）：优先在 `compat.erb` 用纯 ERB 复刻补层；
   - **语料笔误层**（原作者脚本写错、原版容忍或特定语法边界）：用 unified diff 补丁修，**fuzz 必须为 0**，只改 `files` 声明的文件，且每条声明 `reason` 与 `anchor`（无锚必须显式写 `TODO(verify)` 和卡点）；
   - **原版同样拒绝的代码**（如原版词法/解析器同样报错的隐藏调试代码）：才可进 `allowlist` 降级，**必须附原版 Emuera C# `文件:行号` 同拒证据**，且 `parse-allowlist.tsv` 要与当次编译失败集合逐条相等（多一条 stale 或少一条 unexpected 都会失败）。降级后生成的是「调用即抛原版错误」的桩，不是假返回值。

## 3. 提交前跑哪些自检（分清「要不要游戏数据」）

很多外部贡献者第一次跑校验会困惑为什么没装游戏就报红——因为部分闸就是设计来核对真实语料的。**分清楚跑：**

### A. 不需要游戏语料、不需要 Gradle（PR CI 就跑这两条）

```bash
python batch/selftest_compat.py                  # 纯标准库 38 个正反例自检，几秒内跑完
pip install pyyaml
python batch/gen_compatibility_doc.py --check     # 校验矩阵文档与 compat.yaml / MANIFEST.tsv 同步
```

如果你改动了任何 `ports/<id>/compat.yaml`、补丁/补层或 `MANIFEST.tsv` 影响了统计，先执行一次不带 `--check` 的命令刷新文档：

```bash
python batch/gen_compatibility_doc.py
```

它会同时更新 `docs/compatibility.md` 和 `docs/COMPAT-ARCH.md` 的表 2。**请把这两个文件的变更一起提交，不要手改表里的数字。**

### B. 需要本机自备游戏语料（适配或改补丁时必跑）

```bash
# 1) 单端口声明与产物对账（默认 game-root-base 为 C:\game，不在该位置必须传 --game-root-base）
python batch/validate_port.py --port <id> --game-root-base <游戏根基址>

# 2) 干跑固定流水线命令形状（需要游戏根存在，但不编译）
python batch/build_all.py --dry-run --only <id> --game-root-base <游戏根基址>

# 3) 统一回归入口：默认串 validate + dry_run；加 --game-root-base 同样有效
python devtools/compat_regression.py --ids <id> --game-root-base <游戏根基址>
```

注意：

- `validate_port` 的 `inv4-allowlist` 在 allowlist 非空时还需要 `out/<id>/` 里的编译日志做「失败集合 == 清单集合」对账，**没真正编译过就只做静态审阅的话，这一项 FAIL 是缺证据而非配置错**，请在 PR 里贴真实出包后的完整读数。
- `compat_regression.py --ids <id> --compile --smoke` 真出包还要求共享构建槽脚本存在：默认代码里的历史内部路径在你的电脑上一般不存在，需显式传 `--slot-script <路径>` 或设环境变量 `COMPAT_BUILD_SLOT`。真出包环境准备见 README「准备」与「一键出包」。
- 所有出包和编译过程**绝不修改原始游戏目录**（补丁与补层只作用于 staging），不要在原语料目录里手动改脚本。

## 4. PR 说明怎么写

用仓内 PR 模板填好即可，重点写清：

- 改动属于哪一类（补层 / 补丁 / 降级 / 工具或 Studio 修复）；
- 每条补丁/降级的原版行为证据（`文件:行号`）与 C# 锚；
- 你实际跑过的命令与退出码/汇总读数（区分上面 A 类纯自检与 B 类语料实测）；
- 是否重新生成了 `docs/compatibility.md`。

## 5. 协助规范（人工审核，无自动机器人）

本仓由小规模维护团队**人工**查看 Issue 与 PR，没有自动分诊、自动评审或自动合并机器人，也不承诺响应时限；`.github/workflows/validate.yml` 只跑标准库自检与兼容矩阵一致性校验，不会替维护者做决定。

- **按模板提报**：Bug 用「Bug 报告」模板，写清载体（成品 APK / Studio / 批量脚本）、版本或 commit、运行环境、复现步骤与日志；新游戏用「新游戏移植讨论」模板贴只读扫描结果与引擎档判断。
- **PR 保持单一主题**：按 `.github/pull_request_template.md` 附真实读数（区分 A 类纯自检与 B 类语料实测）；影响 `compat.yaml` / 补丁 / `MANIFEST.tsv` 统计时先跑 `python batch/gen_compatibility_doc.py`，把 `docs/compatibility.md` 与 `docs/COMPAT-ARCH.md` 的变更一起提交，不要手改表内数字。
- **先对齐再动手**：新增在册游戏、调整公共流水线步骤或 `compat.yaml` schema 前先开 Issue。
- **AI 辅助**：欢迎使用 AI 辅助，提交者对内容负责；在 PR 末尾简短说明 AI 参与的范围即可。
- **安全问题**：不要公开贴漏洞细节，按 [SECURITY.md](SECURITY.md) 私下报告。

### 不写代码也可以协助

- 用自己手上的正版游戏目录按本文 §3 复现问题，补充 `validate_port` / `compat_regression` 的真实读数；
- 在真机上试玩已发布的成品 APK，按「Bug 报告」模板补机型、Android 版本与日志；
- 校对 README 三语翻译、兼容矩阵与文档说明中的过期描述；
- 协助分诊：复现、去重、把缺信息的 Issue 补齐为可复现报告。
