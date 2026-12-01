# eratohoymaem（eratohoYMAEM）移植备注（分诊修正，未实现补层）

## 分诊修正：**不是 A 类 TR_* 缺层**

- 只读扫描 `C:\game\eratohoYMAEM\ERB`（1239 个 `.ERB/.ERH`）：**`TR_*` 前缀标识符 0 个**，
  没有任何 `TR_NAME` 调用 ⇒ `ports/eratohoymaem/compat/` 无意义，本款**不需要** TR 补层。
- 记录里「TR_ 18」疑指语料自带的 `@*_TR` **定义**名（已定义，不是缺符号），
  与 akumamaid 的「调用 Anchor 原生 `TR_NAME`」是两回事。
- `FAILURES.md` §A/eratohoymaem 的「下一步：把 eraTW 的 TR_* 翻译层…」是模板文字
  （`FAILURES.md:36`），与同段的实际报错（引号未闭合 / 保留名）不符。

## 实际失败（46 条切片，三档同型）

依据 `FAILURES.md` §A/eratohoymaem、§B（`FAILURES.md:32-36`、`:74-77`，未在本 lane 重编）：

- `MAIN/SHOPITEM_STR.ERB:829` `SET`：`"""が閉じられていません`（字符串引号未闭合，语料侧）；
- `MAIN/SHOP/0MAIN.ERB:1681` `#DIM item`：`item` 是 Emuera 保留变量名（写法/方言）；
- 旧报的「IM 54 处 / #DIMS 12 处」已作废：精确 IM token=0，系 DIM 子串误计（见 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md）。

## 归类与归属

- 主体是 **A4 不可修（字符串引号未闭合 / 无法识别语法，四树同拒或无锚）+ A3 保留名（i/input/item/name）**；
  纯 ERB 补层修不了（缺的不是定义）。
- 若后续要给本款做 compat，前提是先有方言支持，届时再评估是否还有符号级缺口。

## TODO(verify)

- 未在本 lane 重编；读数引 `FAILURES.md`。需要新切片清单时用 erbcc 直跑
  （`--engine-profile v24_1824 --foreign-corpus --mode strict`，不经 gradle）。
