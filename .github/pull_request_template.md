## 改动说明

<!-- 一句话说清改了什么、解决什么问题；关联 Issue。 -->

Closes #

## 改动类型

- [ ] 已收录端口的兼容维护（补丁 / ERB 补层 / 降级清单，不换引擎 pin）
- [ ] 新游戏移植（已在 Issue 中讨论过，链接见上）
- [ ] 出包链 / `batch/` 工具修复
- [ ] EraPorter Studio 修复
- [ ] 文档 / 自检脚本 / CI

## 验证读数（区分是否用了真实语料）

```text
# 无需语料的自检（所有 PR 必填）：
python batch/selftest_compat.py
python batch/gen_compatibility_doc.py --check

# 涉及 ports/ 或语料补丁的 PR 另附（写明 --game-root-base 与结果）：
python batch/validate_port.py ...
python batch/build_all.py --dry-run ...
```

## 提交前自查

- [ ] 游戏差异只放在 `ports/<id>/` 的数据里，未在 Python / Kotlin 中按游戏 id 写分支
- [ ] 未修改或提交原始游戏语料；补丁 `fuzz=0`、只改 `files` 声明文件，并带 `reason` 与 `anchor`（或显式 `TODO(verify)`）
- [ ] 降级清单只收「原版 Emuera 同样拒绝」的代码并附 C# 锚，没有拿 allowlist 掩盖引擎 bug
- [ ] 若改动了 `compat.yaml` / 补丁 / 清单影响统计，已运行 `python batch/gen_compatibility_doc.py` 同步生成文档
- [ ] 未把第三方游戏脚本、图片、音频或存档文件提交进仓库
