# FROZEN — EraPorter 冻结说明

本仓是 **一次性项目**，不是活跃维护的分支。

## 身份

- **fork 自**：`eratw-pocket@087e9a952`（[github.com/Poboking/eratw-pocket](https://github.com/Poboking/eratw-pocket)，GPL-3.0）。
- **引擎子模块**：`Kotera`，pin `1543e29f3a7cf463b66178ca170229d116a23ff1`（[github.com/Poboking/Kotera](https://github.com/Poboking/Kotera)，MIT；`git submodule status` 回读值，2026-12-13 按上游 main 同步：core-platform 下沉、ABI 35、ManifestCodec `/11` 文案收口）。
- **用途**：给多款 era 游戏批量产出「各自独立包名」的安卓包（`batch/` + `ports/`）。
- **生命周期**：一次性。打完目标批次即冻结；**不追上游、不 rebase、不长期维护**，上游修复不会自动回流。
- **分支策略**：只有 `main`（单条 init 提交 + 本批增量），不设 develop/release 线。

## 已裁剪 / 将裁剪的功能

按「公开发布时不需要」裁剪；裁剪发生在壳层配置/构建产物层面，不动引擎语义：

- **Mod 导入**（用户侧导入外部 mod 包）——只保留内置载体；
- **素材导入**（玩家自备图片/字体覆盖）；
- **自动更新**（内置更新源 / 差量清单 / 更新 UI）；
- **市场**（Mod 市场等联网分发）；
- **错误上报**（端点与令牌链默认关闭：批量出包固定 `--offline`）；
- **eraTW 专属 overlay**（eraTW 原生教程七页、eraTW 版本线与语料补丁表在第三方通道整表停用）。

## 不同步上游的后果

- 上游 `eratw-pocket` / `Kotera` 的新功能、新引擎档、新语料格式**不会**出现在本仓；需要时请从上游重新 fork，
  不要在本仓上追。
- 本仓的 `devtools/` 是旧单仓时代的脚本，仓结构（app 仓 + Kotera 子模块）与它有路径差；
  `batch/build_all.py` 自带临时 `specs/` 桥兜底（见 [README.md](README.md) 已知问题）。
- 引擎子模块 pin 固定：升级 = 换 pin + 重跑整条批量链 + 重验，不属于本仓范围。

## 复现边界

- 产物只在 `out/`（gitignore），不入库；`batch/games.tsv` 的 PASS/FAIL 是最后一批的现场记录。
- 公开仓不含任何游戏数据；批量的 `game_root` 由使用者自备。
## 对外维护与贡献口径（2026-12-26 明确）

「冻结」针对的是**上游主线追踪**，不影响外部协作者使用 Studio 或提交小范围修复：

- **不做的**：追 `eratw-pocket` / `Kotera` 上游主线、换引擎子模块 pin、引入新引擎能力或改分支模型。
- **欢迎提 PR 的三类**：① 批量出包链（`batch/`、`ports/` 声明模型）或 EraPorter Studio 的确定性缺陷修复；② 已收录 19 款端口在**不换引擎 pin** 前提下的补丁/降级清单修正；③ 文档与仓内自检脚本修正。
- **想新增第 20 款游戏**：先在 [Issues](https://github.com/Poboking/EraPorter/issues) 开「新游戏移植讨论」贴最小扫描结果与原版引擎系，确认口径后再写 `ports/<id>/`；也可以直接用 README 的 EraPorter Studio 自己出包（Studio 面向个人单机自打包，不受上述冻结矩阵限制）。
- **不收的 PR**：在 Python/Kotlin 代码里按具体游戏 id 写 `if` 分支、把未验证的补丁或降级清单当创可贴掩盖引擎问题、把第三方游戏语料或存档文件直接提交进仓。
