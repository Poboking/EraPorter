# erafgok（eraFGOK）移植备注 —— 补层 + 降级 allowlist

## 落点：6 → 4（strict）→ 0（compat，4 条降级桩）

- **原生扩展层**：`compat/erb/SYSTEM/EVENT_DAILY/VARIABLE_DAILY.ERH`（完整原 ERH + 新增一行
  `#DIM CONST デイリー_ジャンル_その他 = 5`）。值/类型取自跨语料同款定义
  `C:/game/eraFL/ERB/SYSTEM/EVENT_DAILY/VARIABLE_DAILY.ERH:55`。修掉
  `口上/107 ガレス/DAILY/_KOJO_DAILY_K107_厨房下働きの正体.ERB:42` 的「未定义标识符」
  + `:39` 切片头 ⇒ strict 失败 6 → 4。
- **不可修（原版同拒，调试面）**：`DEBUG.ERB:239/263/267 + :228 切片头`，
  `{} 内的表达式不是数值型`（`{CSTR:ARG:...}` 字符串变量进数值 `{}`）。
  四树硬锚：emuera-cs `MinorShift.Emuera.Runtime.Script.Data/StrForm.cs:310-315`
  （`CurlyBraceSubWord` 的 operand 必须 `typeof(long)`，否则 `IsNotNumericBrace`）；
  emuera-em / skia-4.981 同 `StrForm.cs:143`。原版也拒 ⇒ 语料缺陷且属未使用调试面，
  按 akumamaid 先例走 degraded allowlist（`parse-allowlist.tsv` 4 条，整切片 THROW 桩）。

## 验证（staging 副本，无 gradle / 不占 build slot）

- staging：`out/lane-33/staging3/ERB`（镜像原语料 + 覆盖补层 ERH）。
- `erbcc compile --mode strict --engine-profile em_ee_1824_v22 ...`：
  **2319 文件 / 16208 切片 / 解析失败 4**（仅 DEBUG.ERB 四条，kojo 常量错已消）。
- `erbcc compile --mode compat --allow-parse-failures ports/erafgok/parse-allowlist.tsv ...`：
  stderr 报「依据容错清单 4 条预期内失败，切片降级为入口 THROW 桩」，
  清单外失败 0（日志 `out/lane-33/verify-compat.log`）；该次进程因机器内存不足 G1 OOM
  在收尾退出 1，但编译段与降级留痕已出。
- `validate_port --port erafgok`：inv0/inv1/inv2/inv3 PASS；inv4 FAIL（需 build_all 重出
  build.log 写 compat 档读数）；inv5/inv6 WARN（旧包无源哈希/冒烟）。

## 出包结果（2026-12-03 重出，lead 收口）

- `python batch/build_all.py --only erafgok` → **PASS**（档位 v24_1824）：
  `eraFGOK-1.0.0+1-3b72846-dirty-full-e1c79457.apk` / 82,476,651 B /
  sha256 `e1c794576e33ea985f0a2f98ae2bc7a9f88cfa8f116c6be1053e8ed9207c99ae`。
- 编译：compat 档，依据容错清单 4 条降级为入口 THROW 桩，**清单外失败 0**；
  补层 `VARIABLE_DAILY.ERH` 已覆盖进 staging（compat_files=[VARIABLE_DAILY.ERH]）。
- 冒烟 `out/erafgok/verify-smoke.json`：load/config/probe 全 pass、errors=[]。
- `validate_port --port erafgok`：**inv0–inv6 全 PASS、0 WARN**（inv5 源哈希一致
  c29213f812df…：2,360 文件 / 18,571,164 字节）。
- 原语料一字节未改（补层与 allowlist 只作用 staging）。
