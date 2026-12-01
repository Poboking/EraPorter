# erafgok（eraFGOK）移植备注（分诊修正，未实现补层）

## 分诊修正：**不是 A 类 TR_* 缺层**

- 只读扫描 `C:\game\eraFGOK\ERB`（2319 个 `.ERB/.ERH`）：**`TR_*` 前缀标识符 0 个**，
  也没有任何 `TR_NAME` 调用 ⇒ `ports/erafgok/compat/` 无意义，本款**不需要**补层。
- 旧的批量记录把三款 eraTW 系语料一起写成「缺 TR_* 补齐层」，对本款是误判：
  `batch/games.tsv` 的 notes 已自证「非 TR_NAME」，`FAILURES.md` §A/erafgok 的
  「下一步」段是模板化文字的复制，与证据不符（`FAILURES.md:27`）。

## 实际失败（3 条切片，三档引擎同型）

依据 `FAILURES.md` §A/erafgok（`FAILURES.md:23-25`，未在本 lane 重编）：

```
DEBUG.ERB:239  PRINTFORMLC [{LOCAL,4,RIGHT}] %CSTRNAME:LOCAL%：{CSTR:ARG:LOCAL}
              → { } 内的表达式不是数值型
DEBUG.ERB:263  PRINTFORML %CSTRNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
DEBUG.ERB:267  PRINTFORMW 修改完毕，%EXNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
```

- 报错点不是缺符号：`CSTRNAME`/`EXNAME` 都是 Emuera 内建名字数组（合法）；
  真正的问题是 **`{ }` 里放了字符串变量**（`{}` 只接受数值表达式，字符串位置要用 `%…%`）。
- 归类：**方言/写法（B 类）**，不是 A 类缺层；处置归 lane-06（方言）或引擎侧裁决，
  不属于 `ports/<id>/compat` 纯 ERB 补层能修的面（补层只能加定义，不能改调用方写法）。

## TODO(verify)

- 本 lane 未重编本款（读数引自 `FAILURES.md`）；若 lane-06 需要新的失败切片清单，
  用 `erbcc compile --engine-profile v24_1824 --foreign-corpus --mode strict` 直跑即可
  （不经 gradle，命令形状见 `ports/akumamaid/NOTES.md` §7）。
