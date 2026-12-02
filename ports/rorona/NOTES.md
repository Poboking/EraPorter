# rorona（Rorona）移植备注（B3 FAIL 重编 + declarative 补丁）

## 实测读数（out/lane-28/runs.jsonl / compile.log）

| 档 | 文件 | 切片 | 成功 | 解析失败切片 | 事件入口 | exit |
|---|---|---|---|---|---|---|
| v24_1824 | 1654 | 8748 | 8767 | 51 | 0 | 1 |
| em_ee_1824_v22 | 1654 | 8766 | 8767 | 2 | 0 | 1 |
| snake_4981 | 1654 | 8763 | 8767 | 8 | 0 | 1 |

## 根因（lead 00:52 实测 + Kotera 探针）

em_ee 档仅剩 2 条解析失败，全部同源：

- `調教関連/61_ABL_UP .ERB:290` `LOCALS '= %UNICODE(0x2717)%` → 「语句解析错误(行:290,列:-1)SET: … 无法识别的语法」
- `調教関連/61_ABL_UP .ERB:0 @ABL_UP` 切片头连带失败（第二条）

探针（out/lead-probe2/3/4）：`LOCALS '= "ABC"` / `LOCALS '= TOSTR(1)` / `LOCALS '= RESULTS:0` 均 OK；`LOCALS '= %…%` 全部「无法识别语法」；`LOCALS = %UNICODE(10007)%` OK。原版 C# 锚 `reference/emuera-em/Emuera/Runtime/Script/Statements/ArgumentBuilder.cs:1161-1188`：AssignmentStr 的 RHS 走 LexicalAnalyzer.Analyse + ExpressionParser.ReduceArguments（表达式），`%…%` 字符串洞不是该处的合法形态 ⇒ 语料笔误，四树同拒。

## 声明式补丁

- `compat/patches/rorona-locals-unicode.patch`：同一文件 **5 处** `%UNICODE(0x2717)%` → `UNICODE(0x2717)`（行 256/266/276/290/321），5 个 hunk，fuzz=0。
- `compat.yaml`：schema 1，engine.profile=em_ee_1824_v22，expected_removed_failures=2。
- 验证：`compat_model.verify_patch_on_pristine` PASS（只改声明文件、反向逐字节还原 pristine）；`validate_port --port rorona` inv0/2/3/4 全 PASS。
- lead 实测 staged corpus strict@em_ee：**1654 文件 / 8767 切片 / 失败 0 / 解析失败 0 / exit 0**（out/lead-rorona3/out4/，program.erbc 34,101,082B sha 3a44a6af…）。

## 待接线

- inv1-engine：out/MANIFEST.tsv 印章仍是 v24_1824（FAIL 包未重出），与 compat.yaml 声明 em_ee 不符 ⇒ 重出包后由印章覆盖。
- inv5-pristine：旧包未记录源哈希（重出后闭合）。
- inv6-smoke：无冒烟证据（FAIL 包未出，重出后补）。
