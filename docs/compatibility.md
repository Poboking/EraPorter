# 逐游戏实测兼容矩阵

> **本文档由脚本生成，请勿手工改数字。**
> 生成：`python batch/gen_compatibility_doc.py`；一致性检查：`python batch/gen_compatibility_doc.py --check`。
> 数据源：`ports/<id>/compat.yaml`、各端口 `parse-allowlist.tsv`、`MANIFEST.tsv`（已发布 APK 清单）与 `batch/games.tsv`（在册端口清单）。

## 汇总

- **端口总数**：`ports/` 与 `batch/games.tsv` 共登记 **19** 个端口；其中 **18** 款收录于根目录 `MANIFEST.tsv`（对应已发布批次产物），其余端口已在仓内声明并记录状态但未进该批 `MANIFEST.tsv`。
- **引擎档分布**：全部 19 端口为 `v24_1824` 9 款 / `em_ee_1824_v22` 8 款 / `snake_4981` 2 款；已发布 18 款为 `v24_1824` 9 款 / `em_ee_1824_v22` 7 款 / `snake_4981` 2 款。
- **零补层直接运行**：19 个端口中 **11** 款零降级切片、零补丁、零 ERB 补层（已发布 18 款中占 **10** 款），只靠选对引擎档与运行时编过并跑通。
- **降级清单**：共 **31** 条，分布在 4 款（`akumamaid` 11、`erafgok` 4、`eramegaten` 5、`erasqc` 11）。这些函数被替换为调用时抛出对应原版错误的桩，不会静默返回虚假结果。
- **语料补丁**：共 **12** 份，分布在 5 款（`erafl` 1、`eramegaten` 1、`eratk` 1、`eratohoymaem` 8、`rorona` 1），用于修语料自带笔误或原版词法差异（逐份原因见各 `compat.yaml` 的 `reason` 与 `anchor`）。
- **ERB 补层**：共 **2** 份文件，分布在 2 款（`akumamaid` `COMPAT_TR.ERB`、`erafgok` `SYSTEM/EVENT_DAILY/VARIABLE_DAILY.ERH`）。

## 端口明细

| Port（id） | 游戏 / 显示名 | 引擎档 | 降级条数 | 补丁数 | ERB 补层 | 发布清单状态 | 版本 | 零补层 |
|---|---|---|---:|---:|---|---|---|
| [`akumamaid`](../ports/akumamaid/) | eraAkumaMaid | `v24_1824` | 11 | 0 | `COMPAT_TR.ERB` | MANIFEST PASS | 1.0.8+9 | — |
| [`eraav`](../ports/eraav/) | eraAV | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.6+7 | ✅ |
| [`eraawt`](../ports/eraawt/) | eraAWT | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.4+5 | ✅ |
| [`erafgok`](../ports/erafgok/) | eraFGOK | `v24_1824` | 4 | 0 | `SYSTEM/EVENT_DAILY/VARIABLE_DAILY.ERH` | MANIFEST PASS | 1.0.3+4 | — |
| [`erainschool`](../ports/erainschool/) | eraInSchool | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.3+4 | ✅ |
| [`erakancolle`](../ports/erakancolle/) | eraKanColle | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.4+5 | ✅ |
| [`eramaouex`](../ports/eramaouex/) | eraMaouEx | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.4+5 | ✅ |
| [`eraqueenaplus`](../ports/eraqueenaplus/) | eraQueenA+ | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.4+5 | ✅ |
| [`eratohoreverse`](../ports/eratohoreverse/) | eratohoReverse | `v24_1824` | 0 | 0 | — | MANIFEST PASS | 1.0.9+10 | ✅ |
| [`erafl`](../ports/erafl/) | eraFL | `em_ee_1824_v22` | 0 | 1 | — | MANIFEST PASS | 1.0.9+10 | — |
| [`eramegaten`](../ports/eramegaten/) | eraMegaten | `em_ee_1824_v22` | 5 | 1 | — | MANIFEST PASS | 1.0.2+3 | — |
| [`eraocg2`](../ports/eraocg2/) | eraOCG2 | `em_ee_1824_v22` | 0 | 0 | — | MANIFEST PASS | 1.0.3+4 | ✅ |
| [`erasqc`](../ports/erasqc/) | eraSQC | `em_ee_1824_v22` | 11 | 0 | — | MANIFEST PASS | 1.0.3+4 | — |
| [`eratk`](../ports/eratk/) | eratk魔改版11.06 | `em_ee_1824_v22` | 0 | 1 | — | MANIFEST PASS | 1.0.1+2 | — |
| [`eratohoreverse-r9a`](../ports/eratohoreverse-r9a/) | eratohoReverse R9A | `em_ee_1824_v22` | 0 | 0 | — | games.tsv PASS（未进 MANIFEST） | — | ✅ |
| [`eratohoymaem`](../ports/eratohoymaem/) | eratohoYMAEM | `em_ee_1824_v22` | 0 | 8 | — | MANIFEST PASS | 1.0.2+3 | — |
| [`rorona`](../ports/rorona/) | Rorona | `em_ee_1824_v22` | 0 | 1 | — | MANIFEST PASS | 1.0.3+4 | — |
| [`eratwmaou`](../ports/eratwmaou/) | eratw魔王改版 | `snake_4981` | 0 | 0 | — | MANIFEST PASS | 1.0.0+1 | ✅ |
| [`eratwt4`](../ports/eratwt4/) | eratw画蛇添足版4.980 | `snake_4981` | 0 | 0 | — | MANIFEST PASS | 1.0.0+1 | ✅ |

## 口径与验证边界

1. **`MANIFEST.tsv` 与 `ports/` 数量不同的原因**：根目录 `MANIFEST.tsv` 是某次打包机 `out/` 归档产物清单快照（含对应 APK 的 sha256、体积、包名与版本），只收录当批已发布包；`ports/<id>/` 与 `batch/games.tsv` 记录所有在册兼容声明，二者差 1 款时以本表「发布清单状态」列区分。本地重新出包后最新的产物清单在 `out/MANIFEST.tsv`（不入库），可用 `python batch/manifest.py --check` 校验实物一致性。
2. **降级清单的含义**：列入 allowlist 的切片会被替换成「调用即抛出对应原版错误」的桩，不参与正常游戏路径；只有确认原版 Emuera 同样拒绝（附 C# 锚）的代码才允许入清单，严禁用降级清单掩盖引擎缺陷。
3. **验证范围与快照边界**：已发布包的实测基线为 Android 模拟器（AVD `eratw_api34`，x86_64 + `libndk_translation`）首事件冒烟（装得上、冷启动、进正片、能推进、无脚本红字、被测进程无 FATAL）与桌面 `vmdbg` 检查；**真机机型差异尚未覆盖**，也不代表全流程零缺陷。这里是「已验证过的基线」，不是对任意第三方游戏或后续版本的无条件承诺。
4. **引擎档 × 方言分歧表**：三档在字符串比较、`GETNUM` 昵称键、`RELATION` 逆引上的行为差异见 [README 引擎档一节](../README.md) 或 [COMPAT-ARCH.md](COMPAT-ARCH.md) 的表 1。
