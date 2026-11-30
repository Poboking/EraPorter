# EraPorter 批量出包 FAIL 证据（2026-12-01）

环境：Windows / JDK 17 / Android SDK / Kotera 子模块 6be2a60f3 / Python 3.14 + PyYAML；
出包参数固定 --foreign-corpus --offline --no-update --allow-debug-sign --no-seed-qol-db --no-require-seed-qol-db。
引擎档按 v24_1824 -> em_ee_1824_v22 -> snake_4981 自动回退；下文命令以首选档为例，同型错误在其余档重复出现（完整证据见 out/<id>/build.log）。

## A 类：缺 eraTW TR_* 补齐层（游戏语料依赖 eraTW 的翻译层函数，原语料没带）

### akumamaid（eraAkumaMaid）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraAkumaMaid/ERB" "-Pout=../out/erbc/akumamaid" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    ABLUP/ABLUP.ERB:131 语句解析错误(行:132,列:-1)PRINTFORM: 解析错误(行:132,列:1): 未定义的标识符 'TR_NAME' | PRINTFORM %TR_NAME(MARK, "屈服刻印"), 10, LEFT%
    ABLUP/ABLUP.ERB:141 语句解析错误(行:142,列:-1)PRINTFORM: 解析错误(行:142,列:7): 未定义的标识符 'TR_NAME' | PRINTFORM  [98] %TR_NAME(MARK, "屈服刻印"), 10, LEFT%-{MARK:屈服刻印, 2}LV
    ABLUP/ABLUP.ERB:21 @PRINT_SHOW_ABLUP_SELECT 切片含解析失败行（函数不可用）
汇总：本款共 191 条解析失败切片，三档引擎均同型。
下一步：把 eraTW 的 TR_* 翻译层（TR_NAME/TR_* 定义文件）作为该游戏专属补齐层随语料编译；或确认这些函数是否来自漏拷的 TRANS/DLC 子目录。

### erafgok（eraFGOK）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraFGOK/ERB" "-Pout=../out/erbc/erafgok" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    DEBUG.ERB:239 语句解析错误(行:240,列:-1)PRINTFORMLC: 解析错误(行:240,列:0): { } 内的表达式不是数值型 | PRINTFORMLC [{LOCAL,4,RIGHT}] %CSTRNAME:LOCAL%：{CSTR:ARG:LOCAL}
    DEBUG.ERB:263 语句解析错误(行:264,列:-1)PRINTFORML: 解析错误(行:264,列:0): { } 内的表达式不是数值型 | PRINTFORML %CSTRNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
    DEBUG.ERB:267 语句解析错误(行:268,列:-1)PRINTFORMW: 解析错误(行:268,列:0): { } 内的表达式不是数值型 | PRINTFORMW 修改完毕，%EXNAME:(LOCAL:2)%当前数值为：{CSTR:ARG:(LOCAL:2)}
汇总：本款共 3 条解析失败切片，三档引擎均同型。
下一步：把 eraTW 的 TR_* 翻译层（TR_NAME/TR_* 定义文件）作为该游戏专属补齐层随语料编译；或确认这些函数是否来自漏拷的 TRANS/DLC 子目录。

### eratohoymaem（eratohoYMAEM）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eratohoYMAEM/ERB" "-Pout=../out/erbc/eratohoymaem" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    MAIN/SHOPITEM_STR.ERB:829 语句解析错误(行:830,列:-1)SET: """が閉じられていません | TSTR:88 += @"乳头正被一旁的奴隶不断捏弄着…\@(TALENT:(TFLAG:731):134 ? 母乳也一抖一抖地喷出来… # \@"
    MAIN/SHOPITEM_STR.ERB:35 @PRINT_SHOPITEM_STR_FOOD 切片含解析失败行（函数不可用）
    MAIN/SHOP/0MAIN.ERB:1681 语句解析错误(行:1682,列:0): 变量名"item"为Emuera所使用的变量名 | #DIM item
下一步：把 eraTW 的 TR_* 翻译层（TR_NAME/TR_* 定义文件）作为该游戏专属补齐层随语料编译；或确认这些函数是否来自漏拷的 TRANS/DLC 子目录。

## B 类：Eremuera / Emuera 专有语法（引擎档不支持的游戏侧扩展语法）

### eramegaten（eraMegaten）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraMegaten/data/ERB" "-Pout=../out/erbc/eramegaten" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:552 语句解析错误(行:553,列:0)CS_DICEROLL_S_STATE: 函数"@CS_DICEROLL_S_STATE"的参数错误:函数定义的参数下标必须指定为一个常量（ArgSubscriptOnlyConst）：'STATE_DATA_V:CSS3_STATE' | @CS_DICEROLL_S_STATE, ARG, ARG:1 = -1, ARG:2, STATE_DATA_V:CSS3_STATE, STATE_DATA_V:CSS3_TURN, STATE_DATA_V:CSS3_SUB1 =
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:572 语句解析错误(行:573,列:0)CS_DICEROLL_STATE: 函数"@CS_DICEROLL_STATE"的参数错误:函数定义的参数下标必须指定为一个常量（ArgSubscriptOnlyConst）：'STATE_DATA_V:CBV_STATE' | @CS_DICEROLL_STATE, ARG, ARG:1 = -1, ARG:2, STATE_DATA_V:CBV_STATE, STATE_DATA_V:CBV_TURN = 1, STATE_DATA_V:CBV_TIMING =
    RPG/イベント/EVENT_34_カードサマナー/CARD_BATTLE/CARD_BATTLE_SYSTEM.ERB:526 @CS_DEMON_SUMMON_FIELD 切片含解析失败行（函数不可用）
汇总：本款共 13 条解析失败切片，三档引擎均同型。
下一步：引擎侧支持该扩展语法（Eremuera 的 IM 变量声明、#DIMS/VARS、STOPBGM/PLAYBGM 等），或在 Kotera 上游 engine profile 登记对应档位；不建议改原语料。

### erasqc（eraSQC）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eraSQC/ERB" "-Pout=../out/erbc/erasqc" "-PeratwEngineProfile=em_ee_1824_v22" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    SYSTEM_DEBUG.ERB:282 语句解析错误(行:283,列:0): 变量名"VARS"为Emuera所使用的变量或者命令名 | #DIMS VARS
    SYSTEM_DEBUG.ERB:295 语句解析错误(行:296,列:0)VARS: 变量名不能为空 | VARS = CFLAG
    SYSTEM_DEBUG.ERB:298 语句解析错误(行:299,列:0)VARS: 变量名不能为空 | VARS = ABL
汇总：本款共 11 条解析失败切片，三档引擎均同型。
下一步：引擎侧支持该扩展语法（Eremuera 的 IM 变量声明、#DIMS/VARS、STOPBGM/PLAYBGM 等），或在 Kotera 上游 engine profile 登记对应档位；不建议改原语料。

### rorona（Rorona）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/Rorona/ERB" "-Pout=../out/erbc/rorona" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    DEBUG/05_MV播放.ERB:258 解析失败 | STOPBGM
    DEBUG/05_MV播放.ERB:259 解析失败 | PLAYBGM BGM_FILE
    DEBUG/05_MV播放.ERB:531 解析失败 | STOPBGM
汇总：本款共 22 条解析失败切片，三档引擎均同型。
下一步：引擎侧支持该扩展语法（Eremuera 的 IM 变量声明、#DIMS/VARS、STOPBGM/PLAYBGM 等），或在 Kotera 上游 engine profile 登记对应档位；不建议改原语料。

### eratohoymaem（eratohoYMAEM）
复现命令（最小：只编译语料）：
    cd Kotera && .\\gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus "-Pcorpus=C:/game/eratohoYMAEM/ERB" "-Pout=../out/erbc/eratohoymaem" "-PeratwEngineProfile=v24_1824" "-PeratwForeignCorpus=1"
关键报错（build.log 原文节选）：
    MAIN/SHOPITEM_STR.ERB:829 语句解析错误(行:830,列:-1)SET: """が閉じられていません | TSTR:88 += @"乳头正被一旁的奴隶不断捏弄着…\@(TALENT:(TFLAG:731):134 ? 母乳也一抖一抖地喷出来… # \@"
    MAIN/SHOPITEM_STR.ERB:35 @PRINT_SHOPITEM_STR_FOOD 切片含解析失败行（函数不可用）
    MAIN/SHOP/0MAIN.ERB:1681 语句解析错误(行:1682,列:0): 变量名"item"为Emuera所使用的变量名 | #DIM item
汇总：本款共 46 条解析失败切片，三档引擎均同型。
下一步：引擎侧支持该扩展语法（Eremuera 的 IM 变量声明、#DIMS/VARS、STOPBGM/PLAYBGM 等），或在 Kotera 上游 engine profile 登记对应档位；不建议改原语料。

## C 类：erbcc 编码器缺陷 ErbcEncodeException ExpressionsArgument（疑似引擎 bug）

### eraawt（eraAWT）
疑似 erbcc 编码 bug（位置/现象，未改 Kotera 子模块）：
    现象：解析/编译全绿（0 失败切片）后，落盘阶段崩溃。
    原始异常与栈：
      Exception in thread "main" com.eratw.port.core.code.ErbcEncodeException: ExpressionsArgument 的类型表与项表长度不一致
      at com.eratw.port.core.code.RecordSink.writeArgument$lambda$4(ErbcWriter.kt:900)
      at com.eratw.port.core.code.RecordSink.record(ErbcWriter.kt:732)
    位置：core-vm/.../code/ErbcWriter.kt:900 RecordSink.writeArgument -> :732 record -> :1274 stmtHead。
