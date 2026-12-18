# eraqueenaplus（eraQueenA+ 人外扩展版）适配笔记

## 语料根

- 现行语料根：`C:\game\eraQueenA+人外扩展版`（`eraqueenaplus` 0.44 汉化魔改 by 失格菌 / 人外拓展版 2021.11）。
- 旧根 `C:\game\eraQueenA+` 与新根逐文件比对（`\r\n`→`\n` 归一后）内容完全一致：525 个 ERB/ERH
  与 318 CSV、65 resources、9 資料、exe 同一 sha256；差异仅为换行（旧 CRLF / 新 LF+UTF-8 BOM）、
  README 文案，以及新根多出 `font/Saitamaar.ttf`。
- 目录名带 `+` 与中文：`batch/games.tsv` 的 `game_root` 按原名登记；Rust 编译腿的排序键表按语料路径
  hash 分目录（`build/erbcc-rs-data/<hash>`），`batch/build_all.py` 会自动 `dump-load-order` 生成。

## 编译/运行核对（2026-12-17）

- Rust 腿（`erbcc.exe compile --engine-profile v24_1824`）产物三件 sha 与旧目录完全一致：
  `program.erbc 0e2b32ad…` / `program.meta d7991338…` / `program.stmt.idx 74a44117…`（与
  `docs/RUST-CHAIN.md` 的 `eraQueenA+（v24_1824）` 登记值一致）。
- 桌面 vmdbg：按「标题 → 新的猎物 → START → 主角设定 → 难度 → 跳过开场 → 不看教程」配方可落到
  第 1 日商店锚点 `Shop_WaitInput`；`explore` 未报红字/缺函数。
- 模拟器（eratw_api34）实装真 APK：标题页 → 主角设定（含 `INPUTS` 姓名输入）→ 开场剧情（`继续 ▶` 翻页）
  → 第 1 日主界面（店主 AB / 所持金 $3000 / 13 项可点），无 FATAL、无红字。
- 口径注意：`profile.json` 的 `gameName`/`appLabel` 已改为 `eraQueenA+人外扩展版`，便于与旧
  `eraQueenA+` 区分；`applicationId` 仍为 `com.eraporter.eraqueena`（同一游戏的升级包）。

## 图片显示修复（2026-12-18）

- 症状：标题图顶部被裁、人物简介立绘整体偏上。对照桌面版 Emuera（字号 17 / 行高 20）确认。
- 根因：Kotera `HtmlRunFlatten.emitImage` 把 `HTML_PRINT <img>` 的百分比 `ypos` 按设备行高
  （38px）折算，原版 `ConsoleImagePart.cs` 是 `ypos × Config.FontSize / 100`（设备字号 32px）；
  本作标题 `ypos='-950'` 与 `CHARA_FACE4` 立绘 `ypos='-200'` 直接写字号百分比，被放大 20/17 倍。
- 修复：`Kotera render HtmlRunFlatten.kt` 百分比 ypos 统一按 `metrics.fontPixelSize` 折算，
  与 `DrawCmd`/`GraphicsSinkBridge` 口径一致；同步更新 `HtmlRunFlattenTest`、`ArtRowOverflowTest`
  （eraTW 语料自带「行数×行高/字号」换算，按字号折回仍精确落在整数行）。
- 复验（新包 `eraqueenaplus-1.0.8+9-51f325d-dirty-full-90480062.apk`，模拟器）：标题图完整、
  顶部留白 ~19px；优人物简介立绘 y=385..602，距「【优】」行顶 90px（PC 等比 88px）；主界面立绘正常。

## 1.0.9+10 重出（2026-12-18 22:17）

- 语料根新增 `emuera.config`（PC 端 Emuera 生成，UTC+8 22:04；3,126 B：字体 宋体 / 字号 17 / 行高 20 /
  窗口 900×700 / 深色底 13,24,38 等），本轮随包（上一版 1.0.8+9 包里 `entries-config 0`）。
  语料本体（525 ERB/ERH）零改动，`source_corpus_sha256` 仍为 `5d527326…`。
- staged `emuera.config` 走了安卓出厂校准：`ITEMS PER LINE FOR PRINTC=4 | MILLISECONDS FOR INFINITE LOOP
  WARNING=360000`（追加在文末两行，原日文键行原样保留），包内 `assets/emuera.config` 3,202 B，
  `entries-config 1 / bytes-config 3202`；vmdbg config 检查 72 键 / 0 告警 / 0 FFFD。
- 产物：`out/eraqueenaplus/eraqueenaplus-1.0.9+10-6ca5928-full-09cdb04e.apk`
  （46,284,280 B / sha256 `09cdb04ed1fb92e5b13f1c425364912ae0170b33a1dc94d50f441327273b7f32`）；
  Rust 腿 v24_1824，`program.erbc` sha 不变 `0e2b32ad…`；verify-smoke PASS（load/config/probe 全过）；
  `validate_port --port eraqueenaplus` 8/8 PASS；`manifest.py --check` 19 行通过。
- 模拟器冒烟（eratw_api34，smoke2.ps1 -Ids eraqueenaplus）：**pass=True** —— A 首屏（使用说明）→
  B「新的猎物 / START / EXTRA」（diff 82.5%，ink 0.59%）→ C 选 START → 提交主角设定；
  `red_word_hits=[]`、`fatal_app=0`、`fatal_foreign=0`，证据 `out/emulator-smoke2/eraqueenaplus.json`。