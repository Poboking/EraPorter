# erasqc（eraSQC）移植备注

状态：**降级放行**（11 条 VARS 调试切片 degraded allowlist；与 akumamaid 同型先例）：
编译面解析失败 11 → 11（兼容档下全部在册、降级成入口 THROW 桩，清单外 0 条）。

## 0. 玩家感知（一句话）

只有「隐藏调试入口 `@DEBUG_FLAG`」不可用；正常玩法、存档、显示层均不受影响。
原版 Emuera/Anchor 对同一段语料同样判「该函数不可用」（§3 有锚）。

## 1. 结论

- 失败分类：**不可修（原版同拒）/ 调试面** —— 不是 Kotera 引擎缺陷，也不是语料笔误。
- 11 条失败全在 `ERB/SYSTEM_DEBUG.ERB` 的 `@DEBUG_FLAG`（源文件 1 基 276–476）：
  `#DIMS VARS` 与 Emuera 内建调试命令 `VARS` 同名，`VARS = CFLAG/ABL/EXP/MARK/TALENT/BASE/JUEL/FLAG/ITEM`
  九处因此被按命令解析成「变量名不能为空」；实际语料里的变量就是 `VARS`（不是 `VARSEL`）。
  另 `@DEBUG_FLAG` 切片头 1 条连带 ⇒ 合计 11 条。
- 三档（v24_1824 / em_ee_1824_v22 / snake_4981）解析失败读数完全相同（各 11 条），
  不是档位能力差异；引擎档选 `em_ee_1824_v22`（与 games.tsv / engine.config.json 一致）。
- **与 akumamaid 完全同型**：akumamaid `ERB/SYSTEM/SYSTEM_DEBUG.ERB` 的 `@DEBUG_FLAG` 同样 11 条
  （1 切片头 + 1 `#DIMS VARS` + 9 处 `VARS = ...`），落 `ports/akumamaid/parse-allowlist.tsv`
  走了 degraded allowlist 路线（compat 档 + `--allow-degraded-corpus`），不是引擎修复也不是语料补丁。

## 2. 语义证据（反编译锚）

- 原版同拒：`GameData/IdentifierDictionary.cs:389-394`（`CheckUserPrivateVarName`
  对 `SystemInstrument/SystemMethod` 冲突给 `warnLevel 2` = 错误行）⇒ `VARS` 作为用户名声明
  在原版就判死，`@DEBUG_FLAG` 本来就是「函数不可用」。
- 与 B3-FAIL-RECON §2 最初「引擎层候选（UseScopedVariableInstruction 开关）」的差别：
  那是候选假设；akumamaid 已用 `IdentifierDictionary.cs:389-394` 钉死原版同拒，
  erasqc 逐条同型，故直接沿用 allowlist 先例（不改引擎）。

## 3. 失败清单（11 条，0 基行号）

来源：`C:/DSH/compat-series/out/lane-28/erasqc/em_ee_1824_v22/compile.log` 原文；
源文件 `C:/game/eraSQC/ERB/SYSTEM_DEBUG.ERB` 逐行核对一致：

| erbcc 键（0 基） | 源文件 1 基 | 内容 |
|---|---|---|
| `SYSTEM_DEBUG.ERB:275` | 276 | `@DEBUG_FLAG, ARG` 切片头（含失败行，整切片降级） |
| `SYSTEM_DEBUG.ERB:282` | 283 | `#DIMS VARS` —— 与内建命令同名 |
| `SYSTEM_DEBUG.ERB:295` | 296 | `VARS = CFLAG` |
| `SYSTEM_DEBUG.ERB:298` | 299 | `VARS = ABL` |
| `SYSTEM_DEBUG.ERB:326` | 327 | `VARS = EXP` |
| `SYSTEM_DEBUG.ERB:347` | 348 | `VARS = MARK` |
| `SYSTEM_DEBUG.ERB:368` | 369 | `VARS = TALENT` |
| `SYSTEM_DEBUG.ERB:411` | 412 | `VARS = BASE` |
| `SYSTEM_DEBUG.ERB:446` | 447 | `VARS = JUEL` |
| `SYSTEM_DEBUG.ERB:472` | 473 | `VARS = FLAG` |
| `SYSTEM_DEBUG.ERB:475` | 476 | `VARS = ITEM` |

## 4. 构建与留痕

- `ports/erasqc/compat.yaml`：schema 1，`engine.profile=em_ee_1824_v22`（与 `engine.config.json` 的
  em_ee/1824+v22+EMv18+EEv57 一致），try 三档，`allowlist.file=parse-allowlist.tsv`，`smoke=required`。
- `ports/erasqc/parse-allowlist.tsv`：11 条 `文件:行号` + 短注；清单必须与当次编译失败集合逐条相等。
- `batch/build_all.py`（契约 §3）：见 allowlist 即追加 `-PcompileMode=compat
  -PallowParseFailures=<清单>`；出包追加 `--allow-degraded-corpus`；随包
  `assets/erbc.v1/manifest.txt` 写 `degraded-slices 11` + 11 条 `degraded 文件:行 文案`；
  构建侧投影写 `out/erasqc/compat.txt`。
- strict 档（无 allowlist）：11 条解析失败，exit 1；兼容档（含 allowlist）：清单外失败 0，
  11 条降级成 THROW 桩（调用时抛原版 `CalledFailedFunc` 文案，不静默返回默认值），exit 0。

## 5. TODO(verify) / 维护

- allowlist 维护：清单须与当次编译的失败集合逐条相等（多一条未命中、少一条未登记都会让 erbcc 退 1）。
  语料升级 / `SYSTEM_DEBUG.ERB` 行号漂移时重跑兼容档，按 stderr 的「容错清单已过期 / 清单外的失败」
  两桶提示更新（两桶修法相反）。
- 真机运行期未验证：正常玩法不经过 `@DEBUG_FLAG`，故降级不影响主流程；如需验证调试入口，
  用桌面 VM 调 `@DEBUG_FLAG` 应抛「函数装载出错」（可被 TRYC 捕获）。

## 6. 验证读数（2026-12-03 lane-32）

- **strict 档**（lane-28 compile.log）：351 文件 / 3419 切片 / 解析失败 11 / exit 1。
- **兼容档直跑验证**（不占 gradle slot，01:36）：`java -Xmx1200m -Deratw.erbcc.parallel=false
  -cp <erbcc install lib> com.eratw.port.erbcc.MainKt compile --corpus C:/game/eraSQC/ERB
  --out C:/DSH/compat-series/out/lane-32/erasqc-compat-direct --mode compat
  --allow-parse-failures ports/erasqc/parse-allowlist.tsv --require-fold --foreign-corpus
  --engine-profile em_ee_1824_v22` → **exit 0 / 41 s**；351 文件 / 3419 切片 /
  成功 3420 / 失败 0 / 解析失败 11（全部在册）；stderr 原文：
  `兼容档：11 条预期内失败，切片降级为入口 THROW 桩随包`；**清单外失败 0 条**；
  manifest.txt 写 `degraded-slices 11` + 11 条 degraded；
  program.erbc 75,742,696 B sha256 `e7ed385e…`，program.meta 798,533 B sha256 `b1d10298…`。
- **build_all 出包未完成**：`build_all --only erasqc`（slot-b，01:25 起跑）在
  `:tools:erbcc:compileCorpus` 阶段因**系统内存耗尽**（native mmap 570 MB 失败，
  hs_err_pid4764.log）BUILD FAILED，随后 2/3 档重试同样会 OOM，已 kill job 并 release slot。
  这是环境资源问题（同机多 lane 并发 Java 进程），**不是 allowlist 或语料问题**
  —— 单线程低堆直跑同样语料+清单 exit 0 已证。
- **冒烟**：无 APK，未跑；`validate_port --port erasqc` inv0/1/2/3/4 PASS
  （inv4 因 build.log 未落兼容档读数暂 FAIL；inv5/6 待重出包闭合）。
- **下一步（组长接线）**：待并发 lane 收工、内存释放后重跑
  `python batch/build_all.py --only erasqc`（可先加
  `-Peratw.erbcc.parallel=false` 逃生开关降内存），再跑
  `verify_apk_smoke.py` 闭合 inv4/5/6。

## 出包结果（2026-12-03 重出，lead 收口）

- `python batch/build_all.py --only erasqc` → **PASS**（档位 v24_1824）：
  `eraSQC-1.0.0+1-3b72846-dirty-full-dc12a766.apk` / 173,730,454 B /
  sha256 `dc12a76640aee8599794b0c2d3d2592585346c49383c5e32fe6c1a739c348726`。
- 编译：compat 档，11 条 VARS 调试面降级为入口 THROW 桩，清单外失败 0。
- 冒烟 `out/erasqc/verify-smoke.json`：load/config/probe 全 pass、errors=[]。
- `validate_port --port erasqc`：**inv0–inv6 全 PASS、0 WARN**（engine.config.json
  已按实际印章对齐 v24_1824；inv5 源哈希 de57c56a0b71…：351 文件 / 40,007,532 字节）。
- 先前那次 OOM 已复现为环境内存问题；本机串行重跑通过。
