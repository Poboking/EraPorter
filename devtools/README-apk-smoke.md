# README-apk-smoke —— APK 统一 vmdbg 冒烟验证

`devtools/verify_apk_smoke.py` 是「每游戏兼容架构契约 v1」（`research/COMPAT-ARCH-CONTRACT.md`）
§4 统一验证接口的实现：给一个**待出货 APK**，输出 `{schema,id,apk,sha256,load_ok,config_ok,probe_ok,errors[],duration_ms}`
的 JSON 与退出码，供 build_all 的 verify 阶段（契约 §3 第 6 步）fail-closed 使用。

## 1. 它验什么（以及为什么不验别的）

| 判据 | 含义 | 做法 |
|---|---|---|
| `load_ok` | 产物装载 + 侧车解析 + 会话装配全部成功 | 阴性对照：`vmdbg call __ERATW_SMOKE_CONTROL_ABSENT__` 期望 `status=NOT_FOUND` / 退出码 2。退出码 1（用法/装配失败）与之天然可分；探针挂掉时仍能独立回答「装得起来吗」 |
| `config_ok` | APK 内 `assets/emuera.config` 可被引擎读成预期语义 | 引擎侧**无观测通道**（任一层解析中止 = `emptyMap()` + 静默回出厂值，`BootHosts.kt:507`），故按 `EmueraConfigParser.readConfigLines` 的同一解码判据在 Python 侧复算：严格 UTF-8 → 回落 windows-31J → 都失败 = UNREADABLE；再按 `splitReadAllLines` 切行；`U+FFFD>0` = BROKEN。无该文件按 ABSENT 且 pass（语料本就没有，引擎走出厂默认链） |
| `probe_ok` | 真执行语句 | 从 `program.erbc` 段 4 函数表选「零形参 + 指令条数最少」且**非事件/方法**的函数，逐个 `vmdbg call` 到第一个 `status=PASS`（缺省最多 5 个候选）；`probe.attempts` 保留每次真实读数 |

刻意**不做**的事（避免把「验过」说大）：

- 不跑业务函数、不跑整局（那是 sweep / explore / hawkeye 的活）；冒烟只要证明「同一条 VM 能跑这条产物」。
- 不解 `CSV/`、`resources/`（契约 §4 的抽取面就是 erbc.v1 + emuera.config）。要拿这个桌面根复跑业务函数，
  必须自己补 CSV/RESOURCES —— lane-11b 首轮缺 CSV 曾让 PALIDX 读出空串（探针根装配问题，非产品问题）。
- `config_ok` 不做**值类型**逐键校验（那要整张 ConfigSpec 注册表）。坏的 value 类型在原版是「该层中止、
  其余层照旧」，与 FFFD 这种「键名全毁」不同级；逐键对照用的 config 审计另见 compat-series `out/lane-20`。
- 不校验 aapt2/zip/签名（那是 `pack_release.py` 的结构自检）；本工具只回答 VM 能不能吃这份 APK。

## 2. 前置：构建 vmdbg（要抢 build slot）

```
python C:/DSH/compat-series/tools/build_slot.py acquire lane-XX
cd C:/DSH/eratw-public/Kotera
# JAVA_HOME=C:/DSH/jdk17、GRADLE_USER_HOME=C:/DSH/gradle-home
./gradlew --configure-on-demand :tools:vmdbg:installDist
python C:/DSH/compat-series/tools/build_slot.py release lane-XX
```

产物目录：`<Kotera>/tools/vmdbg/build/install/vmdbg/lib`。脚本按
`--vmdbg-lib` > `ERATW_VMDBG_LIB` > `<repo>/Kotera/...` > `<repo>/../Kotera/...` > 共享根候选自动定位；
**显式来源指错直接退出码 2，不静默回落到别的 install**（否则「验的是哪一版 VM」不可知）。

## 3. 用法

```
python devtools/verify_apk_smoke.py --apk <apk> --json-out <out.json> [--id <port id>]

# 取证档：每次 vmdbg 的完整 stdout/stderr 落盘 + 保留解出的游戏根
python devtools/verify_apk_smoke.py \
    --apk out/akumamaid/eraAkumaMaid-1.0.2+3-....apk \
    --json-out out/smoke/akumamaid.json \
    --vmdbg-log-dir out/smoke/logs --keep-temp
```

- `--id` 缺省 = APK 父目录名（`out/akumamaid/x.apk` → `akumamaid`），与 ports/&lt;id&gt; 命名对齐。
- `--java` 缺省 JAVA_HOME/bin/java > PATH > `C:/DSH/jdk17`；`--xmx` 缺省 `4g`（>150 MB 产物建议 `6g`）。
- `--probe-steps` 缺省 20000、`--probe-tries` 缺省 5、`--timeout` 缺省 300 s。
- 退出码：`0` = pass；`1` = 冒烟红（`errors` 说明原因）；`2` = 用法/环境错误（APK/vmdbg/Java 不可用）。
- JSON 同时写 `--json-out` 与 stdout；进度行只进 stderr（可 `--quiet`）。

## 4. JSON 字段

契约 §4 必含键：`schema`(=1)、`id`、`apk`、`sha256`(APK 本体)、`load_ok`、`config_ok`、`probe_ok`、
`errors`(非空即红)、`duration_ms`。

证据面（额外，供排障/审计）：

| 字段 | 内容 |
|---|---|
| `config` | status(OK/ABSENT/UNREADABLE/BROKEN) / bytes / sha256 / encoding / bom / lines / key_count / no_separator / fffd / errors / warnings |
| `artifacts` | APK 内 erbc.v1 各条目 + emuera.config 的 bytes/sha256 |
| `erbc` | format_version / instructions / function_count（容器解析读数） |
| `load.control` | 阴性对照的 exit/status/elapsed_ms |
| `probe` | ok / function / instructions / steps / attempts[]（每个候选的 exit/status/steps/message/elapsed_ms） |
| `integrity` | package.report 声明的 program-sha256 / bytes-config 与实际字节的交叉核对（只记读数，不判红） |
| `engine_profile` | `assets/engine-profile.json`（缺省档位印章，如 v24_1824） |
| `warnings` | 非致命读数（config 的 NO_SEPARATOR、meta/erbc 函数数不一致、report 与产物 sha 不符） |
| `vmdbg` / `temp_dir` | 实际使用的 java/lib/xmx；`--keep-temp` 时给解出的游戏根路径 |

## 5. 关键实现口径（改脚本前先读）

- **`--no-digest-check` 是必须的**：APK 里的 erbc 是**出货快照**，`manifest.txt` 的 compiler-digest 记录的是
  出包当时的编译器，拿当前源码树重算必然不一致（实测 akumamaid `17b72ab1`、eraAWT/eraMaouEx `34b88414`）。
  这是 eratw-dbg SKILL §7 点名的豁免姿势（「对拍旧产物显式 --no-digest-check」），不是绕过闸门。
- **probe 候选过滤**：侧车 `program.meta` 的 `function` 行携带真实 flags（`FuncMeta.F_EVENT=1 / F_METHOD=2`，
  锚 `core-vm/.../proc/FuncMeta.kt:334-335`），事件/方法不是普通 CALL 目标（`#FUNCTION` 被 CALL 会 CodeEE）；
  容器函数表 flags 恒 0（`specs/erbc-format.md` §5.5），所以过滤只能走侧车。名字含 `#` 的是事件成员合成键
  （`&lt;KEY&gt;#&lt;defIndex&gt;`），同样排除。
- **函数体指令条数** = 相邻函数 entryPc 差值（末个到代码段尾）。锚 `specs/erbc-format.md` §5.5/§5.6；
  解析器会校验 entryPc 单调，不合法直接报 `program.erbc parse failed`。
- **config 判据** 逐条锚在 `EmueraConfigParser.kt:523-551 / :560-582`（原版回落口径 `EncodingHandler.cs:15-41`）；
  为什么不能靠 vmdbg 结果反推见 `BootHosts.kt:507`（解析中止也是 `emptyMap()`，不抛）。

## 6. 实测（lane-24，2026-12-01，Kotera cf000b842 构建的 installDist）

| 包 | 档位 | sha256 | load/config/probe | probe 函数（指令数/steps） | 历时 |
|---|---|---|---|---|---|
| akumamaid 1.0.2+3 | v24_1824 | `3158f4cb…` | PASS/PASS/PASS | SET_BOUSOU_ABL（2/2） | 4.5 s |
| eraawt 1.0.1+2 | v24_1824 | `b01e27f6…` | PASS/PASS/PASS | CHECK_STATUS_NG_PERSONALITY_PC_2（3/1） | 4.7 s |
| eramaouex 1.0.1+2 | v24_1824 | `4b2913e4…` | PASS/PASS/PASS | END7_3（2/2） | 2.8 s |

负例（证明 fail-closed）：合法 UTF-8 但含 8 个 U+FFFD 的 config → `config_ok=false` / 退出码 1；
`program.erbc` 魔数被改 → `load_ok=false` / 退出码 1；`--vmdbg-lib` 指向不存在目录 → 退出码 2。
证据：`C:/DSH/compat-series/out/lane-24/`（三包 JSON + 逐次 vmdbg 日志 + 负例 JSON）。
