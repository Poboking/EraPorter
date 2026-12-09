# eratohoymaem（eratohoYMAEM）移植备注

状态：**PASS**（2026-12-09 重出；strict 编译 0 失败、degraded = 0）。

## 一、先纠正一条旧归因：这款**不是** A 类 TR_* 缺层

- 只读扫描 `C:\game\eratohoYMAEM\ERB`（1239 个 `.ERB/.ERH`）：`\bTR_[A-Z0-9_]+\b` **命中 0 次**，
  没有任何 `TR_NAME` 调用 ⇒ 本款**不需要** `compat/erb` 补层，`ports/eratohoymaem/compat/erb` 不存在。
- 旧记录里的「TR_ 18」指的是语料自带的 `@*_TR` **函数定义名**（已定义，不是缺符号），
  与 akumamaid 的「调用 Anchor 原生 `TR_NAME`」是两回事（见 `ports/akumamaid/compat/erb/COMPAT_TR.ERB`）。
- `FAILURES.md` 早期那段「下一步：把 eraTW 的 TR_* 翻译层补上」是模板文字，与本款实际报错不符。

## 二、引擎档：必须 em_ee_1824_v22（不是 v24）

三条命令/函数在 v24 的命令面里不存在（Kotera `core-vm/.../compat/EngineProfileData.kt`：
`V24_COMMANDS` 无 `TRYCALLFORMF`/`UPDATECHECK`，`SNAKE_COMMANDS` 与 `EM_EE_COMMANDS` 有）：

| 语料位置 | 用法 | v24 | em_ee |
|---|---|---|---|
| `MAIN/SYSTEM/IMAGE.ERB:262,287` | `TRYCALLFORMF KOJO_%kojo_index(ARG)%_IMAGE_FACE` | 解析失败（整条命令不认） | 通过 |
| `MAIN/SYSTEM/TITLE.ERB:185` | `UPDATECHECK` | 解析失败 | 通过 |

实测：同语料 v24 失败切片 50 条 / em_ee 44 条；两档都只剩「保留名 + 2 处笔误」这一类。

## 三、剩下的 44 条全是语料自带缺陷，8 份声明式补丁清零

### 3.1 两处笔误（1 + 1 条）

1. `MAIN/SHOPITEM_STR.ERB:830`（切片 `@PRINT_SHOPITEM_STR_FOOD`，语料内 5 处调用）
   ```erb
   TSTR:88 += @"…\@(TALENT:(TFLAG:731):134 ? 母乳也一抖一抖地喷出来… # \@"
   ```
   行内条件缺右括号（同一函数上一行 `:86` 是正确形态 `\@(条件) ? 真 # 伪\@`）。补 `)` 即可。
   报错原文：`SHOPITEM_STR.ERB:829 语句解析错误(行:830,列:-1)SET: """が閉じられていません`。

2. `MESSAGE/MESSAGE.ERB:1686`（切片 `@PRINT_KOJO_CUSTOM_BUTTON`，2 处调用）
   ```erb
   TFLAG:40 = STRLENS(%custom_button_name:button%)
   ```
   `%…%` 字符串洞只能出现在 PRINT 系命令的字符串实参里，表达式实参位非法。改传变量项
   `custom_button_name:button`，语义不变。

### 3.2 局部变量与 Emuera 系统变量同名（21 条语句 / 17 个切片）

原版 `CheckUserPrivateVarName`（`GameData/IdentifierDictionary.cs:360-394`）对
**SystemVariable / SystemInstrument** 冲突判 warnLevel 2 ⇒ 该 `#DIM` 行无效、变量不登记、
形参随之少一位，**调用即错**。Kotera 同表同文案（`core-vm/.../frontend/Symbols.kt:286-291`；
单字母 `A..Z` 系统变量表见 `stmt/BuiltinSymbols.kt:106/114/116-117` 与 `specs/variables.yaml`
「A..Z: index 26..51」）。涉及的保留名：

- `item`（系统变量 ITEM）：`MAIN/SHOP/0MAIN.ERB` `@search_satisfied`；`MAIN/list_style.ERB`
  `@charadata_list_search` / `_craft` / `_cure_whore`
- `name`（系统变量 NAME）：`MAIN/SYSTEM/GENERAL.ERB` `@gain_talents` / `@lose_talents`
- `i`（A..Z 单字母系统变量）：`common/common_utils/utils_array.erb`（9 个函数）、`utils_color.erb`
  `@get_color_between`、`uitls_base64.erb` `@base64_encode` / `@base64_decode`
- `input`（系统**命令**名）：`utils_array.erb` 的 4 个 `*_push` / `*_shift` 函数形参

处置：**整段改名**（`item→item_`、`name→name_`、`i→i_`、`input→input_`），形参个数与下标语义不变，
函数由「原版也不可用」变为可用。原语料未改：补丁只落构建期镜像（`out/eratohoymaem/compat.txt`
记着原语料哈希 `f7b80d4f…` / 1252 文件 / 55,566,933 字节）。

其中 `@search_satisfied` 是本款**唯一被动态调用**的一员（`0MAIN.ERB:1735`
`CALL get_chara_list(chara_list, "search_satisfied", TFLAG:0, ARG)`）——它不能降级，必须改名修好，
所以本款最终**没有 allowlist、没有 degraded 切片**。

## 四、复现与验收

最小复现（只编译语料，不经 gradle）：
```
erbcc compile --corpus C:\game\eratohoYMAEM\ERB --out <tmp> --mode strict \
  --foreign-corpus --engine-profile em_ee_1824_v22
```
期望：`编译：文件 1239 切片 44714 成功 44731 失败 0 解析失败切片 0`。

整包：
```
python batch/build_all.py --only eratohoymaem --game-root-base C:\game
```
验收口径：APK 内 `assets/erbc.v1/manifest.txt` 无 `degraded-slices` 段；vmdbg 冒烟
（load / config / probe）全绿；`batch/manifest.py --check` exit 0。

## 五、留给下一位的注意点

- 这款的 `#DIM i` / `#DIM item` 不是「方言」也不是「引擎缺失」，是**语料 bug**；如果以后有人
  想让引擎放宽 `checkUserPrivateVarName`，请先读 `Symbols.kt:281-296` 的 KDoc：四树同判。
- `common/common_utils/*` 是作者从公共 ERB 库搬来的工具集，命名习惯与 Emuera 保留名冲突，
  换游戏时可能再次出现（全库扫描：目前 15 款里只有本款命中）。
- v24 与 em_ee 的命令面差异不止这两条，换档时先看 `EngineProfileData.kt` 三张命令集。
