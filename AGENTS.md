# AGENTS.md — AI 编程助手协助规范

先读 [README.md](README.md)、[FROZEN.md](FROZEN.md) 与 [CONTRIBUTING.md](CONTRIBUTING.md)；本文件只补充自动化协助者不得违反的不变量。

- **冻结口径**：这是 `eratw-pocket` 的冻结 fork，不追上游 `eratw-pocket` / `Kotera` 主线、不随意换引擎子模块 pin、不做长期功能演进。
- **游戏差异只落数据**：禁止在 Python / Kotlin 代码里按具体游戏 `id` 写 `if` 分支；差异只允许落在 `ports/<id>/`（`compat.yaml` 的 `compat.erb` / `patches` / `allowlist`），三层职责不得混用；降级必须附原版 Emuera C# `文件:行号` 同拒证据。
- **矩阵文档只许生成**：改动任何 `ports/<id>/compat.yaml`、补丁/补层或 `MANIFEST.tsv` 后跑 `python batch/gen_compatibility_doc.py`，把 `docs/compatibility.md` 与 `docs/COMPAT-ARCH.md` 一起提交，不要手改表内数字。
- **自检**：提交前跑 `python batch/selftest_compat.py` 与 `python batch/gen_compatibility_doc.py --check`；改端口声明时再按 `CONTRIBUTING.md` §3 跑需要语料的校验，并在 PR 里贴真实读数。
- **禁止带入**原始游戏语料、成品 APK 内的第三方游戏资源、个人路径、令牌或签名密钥；绝不修改用户原始游戏目录（补丁/补层只作用于 staging）。
- **人工审查**：本仓没有分诊/评审机器人（CI 只跑自检与矩阵一致性），Issue 与 PR 需自解释；PR 末尾用一句话说明 AI 参与范围。