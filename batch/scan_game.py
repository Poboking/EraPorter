#!/usr/bin/env python3
"""只读扫描一个 era 游戏根，产出批量出包要用的体检 JSON + 人能读的结论。

批量出包（batch/build_all.py）在真启动 Gradle 之前先跑本扫描，回答三件事：

1. 这个根能不能编：ERB / CSV / resources / sound / plugins 到底在哪、有多少、
   emuera.config 落在哪一层；eraMegaten 这类「游戏根下面还套一层 data/」的仓库
   会被点名并给出 suggested_game_root。
2. 该用哪个引擎档：按仓库里既有口径推断（含 +EM 与 +EE 的文件名 ⇒ em_ee；
   Skia/4.981 ⇒ snake；其余 1.824 家族 / Eremuera 先按 v24）。推断只给
   「首选 + 回退顺序」，真编译失败由 build_all.py 按顺序换档。
3. 有什么坑：非 ASCII 文件名比例（编码面历史坑）、缺 emuera.config、根里有 .git
   （开发检出而非发行树）、体积/文件数（编译时间与 APK 体积）等。

本脚本只读：不建目录、不改文件、不跑 Gradle、不写 games.tsv。

A 类分诊（lane-09 起）
---------------------
编译失败不只有「缺层」，本脚本可以把失败归因到四类之一（详见文件后半段 §A 类分诊）：

- A1 语料缺 ERB 层：未定义符号在其它同源语料/自身语料里有定义（定义层没收进来）；
- A2 原生扩展：符号在游戏自带定制引擎 exe 里命中且语料 0 定义（需要 compat 层/shim）；
- A3 档位能力：命令/保留名的档位差异（STOPBGM/LOCALF/VARS，归 Engine Profile 能力表）；
- A4 未知 fork 不兼容：无参考源码、原版四树同拒，净不可修。

分诊需要三个输入面：erbcc 编译日志（GBK/UTF-8 自适应）、exe 原生符号探针
（batch/probe_exe.py，可单跑）、以及跨语料定义索引（本脚本内建，--preflight 时全量建一次）。
15 款批量自检用 --preflight（输出 a-preflight.json + 人读摘要）：

    python batch/scan_game.py --preflight --json-out C:/DSH/compat-series/verify/a-preflight.json

单款分诊：

    python batch/scan_game.py C:/game/eraAkumaMaid --log out/akumamaid/build.log --triage

用法::

    python batch/scan_game.py C:/game/eraAV                # 人读结论(stderr) + JSON(stdout)
    python batch/scan_game.py C:/game/eraMegaten --json-out scan.json
    python batch/scan_game.py C:/game/eraAV --json-only    # 只吐 JSON（给脚本吃）
    python batch/scan_game.py C:/game/eraAV --strict       # 有 fail 级体检就退出码 1

纯 Python 标准库；Windows 上额外用 ctypes 读 exe 的 FileVersion（读不到不算错）。
"""
from __future__ import annotations

import argparse
import ctypes
import json
import os
import re
import sys
import time

SCHEMA_VERSION = 1

# 引擎档回退顺序的缺省口径（与 ports/*/engine.config.json、batch/build_all.py 同源）。
DEFAULT_TRY_ORDER = ("v24_1824", "em_ee_1824_v22", "snake_4981")
PROFILE_IDS = DEFAULT_TRY_ORDER

ERB_EXTS = (".erb", ".erh")
SKIP_DIRS = {".git", ".gradle", ".kotlin", "__pycache__"}
# 游戏根的「数据面」子目录名：eraMegaten 把 ERB/CSV/config 全放在 data/ 里。
NESTED_ROOT_CANDIDATES = ("data",)
RESOURCES_NAMES = ("resources", "RESOURCES", "Resources")
SOUND_NAMES = ("sound", "SOUND", "Sound")
CSV_NAMES = ("CSV", "csv", "Csv")
ERB_NAMES = ("ERB", "erb", "Erb")
PLUGIN_NAMES = ("plugins", "Plugins", "PLUGINS")

# 体积/数量阈值：只用来生成提示，不判死。
WARN_TOTAL_FILES = 20000
WARN_TOTAL_BYTES = 2 * 1024 ** 3
WARN_NON_ASCII_RATIO = 0.30


# ------------------------------------------------------------------ 小工具

def _version_from_exe(path: str) -> str:
    """读 PE 的 FileVersion（仅 Windows；任何失败都返回空串，绝不抛）。"""
    if os.name != "nt":
        return ""
    try:
        from ctypes import wintypes

        ver_dll = ctypes.WinDLL("version")
        file_name = os.path.abspath(path)
        size = ver_dll.GetFileVersionInfoSizeW(file_name, None)
        if not size:
            return ""
        buf = ctypes.create_string_buffer(size)
        if not ver_dll.GetFileVersionInfoW(file_name, 0, size, buf):
            return ""
        fixed = ctypes.c_void_p()
        length = wintypes.UINT()
        if not ver_dll.VerQueryValueW(buf, "\\", ctypes.byref(fixed), ctypes.byref(length)):
            return ""
        if not fixed.value or length.value < 52:
            return ""
        data = ctypes.cast(fixed, ctypes.POINTER(ctypes.c_uint32))
        # VS_FIXEDFILEINFO：dwSignature, dwStrucVersion, dwFileVersionMS, dwFileVersionLS ...
        ms, ls = data[2], data[3]
        return "%d.%d.%d.%d" % (ms >> 16, ms & 0xFFFF, ls >> 16, ls & 0xFFFF)
    except Exception:
        return ""


def _is_ascii(text: str) -> bool:
    try:
        text.encode("ascii")
        return True
    except UnicodeEncodeError:
        return False


def _find_child(root: str, names: tuple) -> str:
    """在 root 下按候选名找一个真实存在的目录，返回绝对路径或空串。"""
    for name in names:
        cand = os.path.join(root, name)
        if os.path.isdir(cand):
            return cand
    return ""


def _walk(root: str):
    """递归遍历（跳过 .git/.gradle 等），逐个 yield (dirpath, filename, size)。

    用 os.scandir 而不是 os.walk：本目录树动辄上万文件，scandir 的 DirEntry 自带
    is_file/st_size，省掉一次 stat 往返（历史实测逐项 stat 是本机主要 I/O 成本）。
    """
    stack = [root]
    while stack:
        cur = stack.pop()
        try:
            with os.scandir(cur) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            if entry.name not in SKIP_DIRS:
                                stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False):
                            yield cur, entry.name, entry.stat(follow_symlinks=False).st_size
                    except OSError:
                        continue
        except OSError:
            continue


def _count_files(directory: str, exts: tuple | None = None) -> tuple[int, int]:
    """目录递归计数 → (文件数, 总字节)。exts 非空时只数这些扩展名（大小写不敏感）。"""
    count = 0
    total = 0
    if not directory or not os.path.isdir(directory):
        return 0, 0
    for _dirpath, name, size in _walk(directory):
        if exts is not None and not name.lower().endswith(exts):
            continue
        count += 1
        total += size
    return count, total


def _file_version_list(root: str) -> list:
    """游戏根（一层）下的 exe 列表，带 PE FileVersion。"""
    rows = []
    try:
        entries = sorted(os.scandir(root), key=lambda e: e.name.lower())
    except OSError:
        return rows
    for entry in entries:
        try:
            if entry.is_file(follow_symlinks=False) and entry.name.lower().endswith(".exe"):
                rows.append({
                    "name": entry.name,
                    "bytes": entry.stat(follow_symlinks=False).st_size,
                    "file_version": _version_from_exe(entry.path),
                })
        except OSError:
            continue
    return rows


# ------------------------------------------------------------------ 引擎推断

def suggest_engine(executables: list, game_root: str) -> dict:
    """按仓库既有口径推断首选引擎档 + 回退顺序。

    口径（与 README / ports 生成说明一致）：

    - exe 文件名同时含 +EM 与 +EE（EM+EE 系列，如 Emuera1824+v18+EMv17+EEv43）
      ⇒ em_ee_1824_v22；
    - 文件名含 Skia，或根名含 4.981，或根里 version.txt/README 出现 4.981 ⇒ snake_4981；
    - 文件名含 1824 / 1.824+vN / 1.824cn，或 PE FileVersion 是 1.824.x ⇒ v24_1824；
    - 都认不出（Eremuera 单文件版等）⇒ 先按 v24_1824 试，回退顺序照旧。
    """
    evidence = []
    names = [str(e.get("name", "")).lower() for e in executables]
    versions = [str(e.get("file_version", "")) for e in executables]

    em_ee_hit = any(("+em" in n and "+ee" in n) for n in names)
    if em_ee_hit:
        evidence.append("exe 文件名同时含 +EM 与 +EE")
    skia_hit = any("skia" in n for n in names)
    if skia_hit:
        evidence.append("exe 文件名含 Skia")
    if "4.981" in os.path.basename(os.path.normpath(game_root)):
        skia_hit = True
        evidence.append("游戏根目录名含 4.981")
    v24_hit = any("1824" in n for n in names) or any(v.startswith("1.824") for v in versions)
    if v24_hit:
        evidence.append("exe 文件名或 FileVersion 是 1.824 家族")

    if em_ee_hit:
        primary = "em_ee_1824_v22"
    elif skia_hit:
        primary = "snake_4981"
    else:
        primary = "v24_1824"
        if not v24_hit:
            evidence.append("未识别到版本标记：Eremuera/未知系列先按 v24_1824 试")
    try_order = [primary] + [p for p in DEFAULT_TRY_ORDER if p != primary]
    return {
        "suggested": primary,
        "try_order": try_order,
        "evidence": evidence,
    }


# ------------------------------------------------------------------ 主扫描

def _detect_effective_root(game_root: str) -> tuple[str, str]:
    """识别「数据面还在更深一层」的仓库（eraMegaten/data）。

    返回 (effective_root, note)。根自己就有 ERB 或 CSV ⇒ effective = 根，note 空。
    否则看 data/ 之类的一层子目录，命中则返回它并给出提示。
    """
    if _find_child(game_root, ERB_NAMES) or _find_child(game_root, CSV_NAMES):
        return game_root, ""
    for name in NESTED_ROOT_CANDIDATES:
        cand = os.path.join(game_root, name)
        if os.path.isdir(cand) and (_find_child(cand, ERB_NAMES) or _find_child(cand, CSV_NAMES)):
            return cand, "数据面在子目录 %s/ 下（出包时 --game-root 应指向这里）" % name
    return game_root, ""


def _locate_config(root: str, effective_root: str) -> str:
    """emuera.config 的位置（相对 game_root；找不到返回空串）。"""
    for cand_root in (effective_root, root):
        cand = os.path.join(cand_root, "emuera.config")
        if os.path.isfile(cand):
            rel = os.path.relpath(cand, root)
            return "" if rel == "." else rel.replace(os.sep, "/")
    return ""


def scan_game_root(game_root: str, log_path: str = "", probe_exes: bool = False) -> dict:
    """扫描一个游戏根 → 体检 dict（纯只读）。

    log_path 非空时把 erbcc 编译日志解析结果挂在 ``compile_log``；probe_exes=True 时把
    exe 原生符号探针结果挂在 ``probe``（见本文件 §A 类分诊）。两个都是可选面：
    缺省行为与 lane-09 之前完全一致（只做目录/计数/引擎推断体检）。
    """
    started = time.time()
    game_root = os.path.abspath(game_root)
    checks = []

    def add(level: str, code: str, message: str) -> None:
        checks.append({"level": level, "code": code, "message": message})

    if not os.path.isdir(game_root):
        add("fail", "game_root_missing", "游戏根不存在：%s" % game_root)
        return {
            "schema": SCHEMA_VERSION,
            "scanned_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "game_root": game_root,
            "game_root_name": os.path.basename(os.path.normpath(game_root)),
            "effective_game_root": "",
            "engine": {"suggested": "", "try_order": [], "evidence": []},
            "checks": checks,
            "summary": {"failures": 1, "warnings": 0, "ok": False},
        }

    effective_root, nested_note = _detect_effective_root(game_root)
    if nested_note:
        add("warn", "nested_game_root", nested_note)

    erb_dir = _find_child(effective_root, ERB_NAMES)
    csv_dir = _find_child(effective_root, CSV_NAMES)
    resources_dir = _find_child(effective_root, RESOURCES_NAMES)
    sound_dir = _find_child(effective_root, SOUND_NAMES)
    plugins_dir = _find_child(effective_root, PLUGIN_NAMES)
    config_rel = _locate_config(game_root, effective_root)
    executables = _file_version_list(game_root)

    total_files = 0
    total_bytes = 0
    non_ascii = 0
    for _dirpath, name, size in _walk(game_root):
        total_files += 1
        total_bytes += size
        if not _is_ascii(name):
            non_ascii += 1

    erb_count, erb_bytes = _count_files(erb_dir, ERB_EXTS)
    csv_count, _ = _count_files(csv_dir, (".csv",))
    resources_count, _ = _count_files(resources_dir)
    sound_count, _ = _count_files(sound_dir)
    plugins_count, _ = _count_files(plugins_dir)
    erh_count = 0
    if erb_dir:
        for _d, name, _s in _walk(erb_dir):
            if name.lower().endswith(".erh"):
                erh_count += 1

    # ---- 体检判据 ----
    if not erb_dir:
        add("fail", "erb_missing", "找不到 ERB 目录：脚本无处可编")
    elif erb_count == 0:
        add("fail", "erb_empty", "ERB 目录里没有 .erb/.erh 文件")
    else:
        add("ok", "erb", "ERB：%d 个脚本（%d 个 .erh / %d 字节）" % (erb_count, erh_count, erb_bytes))
    if not csv_dir:
        add("warn", "csv_missing", "找不到 CSV 目录：角色/变量定义可能缺表")
    else:
        add("ok", "csv", "CSV：%d 个 .csv" % csv_count)
    if config_rel:
        add("ok", "emuera_config", "emuera.config：%s" % config_rel)
    else:
        add("info", "emuera_config_missing",
            "没有 emuera.config：走引擎缺省配置（存档模式/窗口设置用缺省值）")
    if executables:
        desc = "；".join(
            "%s%s" % (e["name"], (" " + e["file_version"]) if e.get("file_version") else "")
            for e in executables
        )
        add("ok", "exe", "exe：%s" % desc)
    else:
        add("warn", "exe_missing", "游戏根里没有 .exe：无法从宿主版本反推引擎档，只能按文件名猜")
    if resources_dir:
        add("ok", "resources", "resources：%d 个文件" % resources_count)
    if sound_dir:
        add("ok", "sound", "sound：%d 个文件" % sound_count)
    if plugins_dir:
        add("ok", "plugins", "plugins：%d 个文件" % plugins_count)
    if total_files and non_ascii / total_files > WARN_NON_ASCII_RATIO:
        add("warn", "non_ascii_filenames",
            "非 ASCII 文件名 %d / %d（%.0f%%）：Windows 编码面历史坑，注意归档/解包路径"
            % (non_ascii, total_files, 100.0 * non_ascii / total_files))
    if total_files > WARN_TOTAL_FILES:
        add("warn", "too_many_files",
            "文件数 %d 偏大：全量编译与 APK 体积都会显著变慢" % total_files)
    if total_bytes > WARN_TOTAL_BYTES:
        add("warn", "too_large",
            "游戏根 %.2f GiB 偏大：完整包会很大，必要时考虑只随 erbc（--skip-assets）" % (
                total_bytes / 1024 ** 3))
    if os.path.isdir(os.path.join(game_root, ".git")):
        add("warn", "git_checkout",
            "游戏根是 git 检出（含 .git）：通常是开发树而非玩家发行树，出包前确认内容完整")
    if effective_root != game_root:
        add("warn", "effective_root",
            "实际数据根 = %s（--game-root 用这个）" % effective_root)

    engine = suggest_engine(executables, game_root)
    add("info", "engine_suggest", "建议引擎档 %s（回退顺序 %s）" % (
        engine["suggested"], " → ".join(engine["try_order"])))

    failures = sum(1 for c in checks if c["level"] == "fail")
    warnings = sum(1 for c in checks if c["level"] == "warn")
    result = {
        "schema": SCHEMA_VERSION,
        "scanned_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "game_root": game_root,
        "game_root_name": os.path.basename(os.path.normpath(game_root)),
        "effective_game_root": effective_root,
        "nested_note": nested_note,
        "erb_dir": os.path.relpath(erb_dir, game_root).replace(os.sep, "/") if erb_dir else "",
        "csv_dir": os.path.relpath(csv_dir, game_root).replace(os.sep, "/") if csv_dir else "",
        "resources_dir": os.path.relpath(resources_dir, game_root).replace(os.sep, "/")
        if resources_dir else "",
        "sound_dir": os.path.relpath(sound_dir, game_root).replace(os.sep, "/")
        if sound_dir else "",
        "plugins_dir": os.path.relpath(plugins_dir, game_root).replace(os.sep, "/")
        if plugins_dir else "",
        "emuera_config": config_rel,
        "executables": executables,
        "counts": {
            "total_files": total_files,
            "total_bytes": total_bytes,
            "erb_files": erb_count,
            "erb_bytes": erb_bytes,
            "erh_files": erh_count,
            "csv_files": csv_count,
            "resources_files": resources_count,
            "sound_files": sound_count,
            "plugins_files": plugins_count,
            "non_ascii_filenames": non_ascii,
        },
        "engine": engine,
        "checks": checks,
        "summary": {
            "failures": failures,
            "warnings": warnings,
            "ok": failures == 0,
            "elapsed_ms": int((time.time() - started) * 1000),
        },
    }

    # ---- 可选输入面（A 类分诊）：erbcc 编译日志 / exe 原生符号探针 ----
    if log_path:
        try:
            result["compile_log"] = parse_compile_log(log_path)
        except OSError as exc:
            result["compile_log"] = {"error": str(exc), "path": os.path.abspath(log_path)}
    if probe_exes:
        try:
            result["probe"] = probe_exe_root(game_root)
            # 数据面在 data/ 下的仓库（eraMegaten）：引擎 exe 在外层，补探一层根级 exe。
            probe_parent = bool(nested_note) or \
                os.path.basename(os.path.normpath(game_root)).lower() in NESTED_ROOT_CANDIDATES
            if probe_parent:
                parent_root = os.path.dirname(os.path.normpath(game_root))
                if parent_root and os.path.isdir(parent_root) and \
                        os.path.normcase(parent_root) != os.path.normcase(game_root):
                    result["probe"] = _merge_probes(result["probe"],
                                                    probe_exe_root(parent_root, recursive=False))
        except Exception as exc:  # 探针失败不影响体检结论
            result["probe"] = {"error": "%s: %s" % (type(exc).__name__, exc)}
    return result


# ------------------------------------------------------------------ 人读输出

LEVEL_TAG = {"ok": "OK  ", "info": "INFO", "warn": "WARN", "fail": "FAIL"}


def format_report(scan: dict) -> str:
    """把扫描结果渲染成人能读的体检结论（纯文本，多行）。"""
    lines = []
    lines.append("== 游戏根体检：%s ==" % scan.get("game_root_name", "?"))
    lines.append("路径：%s" % scan.get("game_root", ""))
    if scan.get("effective_game_root") and \
            os.path.normcase(scan["effective_game_root"]) != os.path.normcase(scan.get("game_root", "")):
        lines.append("实际数据根：%s" % scan["effective_game_root"])
    counts = scan.get("counts") or {}
    if counts:
        lines.append(
            "规模：%d 文件 / %.1f MiB；ERB %d / CSV %d / resources %d / sound %d / plugins %d"
            % (counts.get("total_files", 0), counts.get("total_bytes", 0) / 1024 ** 2,
               counts.get("erb_files", 0), counts.get("csv_files", 0),
               counts.get("resources_files", 0), counts.get("sound_files", 0),
               counts.get("plugins_files", 0)))
        lines.append("非 ASCII 文件名：%d" % counts.get("non_ascii_filenames", 0))
    engine = scan.get("engine") or {}
    if engine.get("suggested"):
        lines.append("建议引擎档：%s（回退顺序：%s）"
                     % (engine["suggested"], " → ".join(engine.get("try_order", []))))
        for ev in engine.get("evidence", []):
            lines.append("  证据：%s" % ev)
    lines.append("")
    checks = scan.get("checks") or []
    for item in checks:
        lines.append("  [%s] %s" % (LEVEL_TAG.get(item.get("level", ""), item.get("level", "")),
                                    item.get("message", "")))

    compile_log = scan.get("compile_log") or {}
    triage = scan.get("triage") or {}
    if compile_log and not triage:
        lines.append("")
        lines.append("-- 编译日志 --")
        lines.extend("  " + text for text in _format_compile_log(compile_log))
    if triage:
        lines.append("")
        lines.append("-- A 类分诊 --")
        lines.extend("  " + text for text in _format_triage(triage))
    summary = scan.get("summary") or {}
    lines.append("")
    if summary.get("failures"):
        lines.append("结论：不可打包（%d 个 FAIL）—— 先修上面的 FAIL 项。"
                     % summary["failures"])
    elif summary.get("warnings"):
        lines.append("结论：可打包，但有 %d 个告警（先确认告警是否可接受）。"
                     % summary["warnings"])
    else:
        lines.append("结论：可打包，无告警。")
    lines.append("下一步：python batch/build_all.py --only <id> --dry-run 看命令；"
                 "或直接 python batch/build_all.py --only <id> 真出包。")
    if summary.get("elapsed_ms") is not None:
        lines.append("（扫描耗时 %d ms，只读）" % summary["elapsed_ms"])
    return "\n".join(lines)


# ================================================================== A 类分诊
#
# 目标（lane-09）：把「编译失败」从一句「不可打包」升级为可归因的 A 类分诊——
#
#   A1 语料缺 ERB 层   未定义符号在其它同源语料/自身语料里有定义（定义层没收进来）；
#   A2 原生扩展        符号在游戏自带定制引擎 exe 里命中且语料 0 定义（要 compat shim）；
#   A3 档位能力        命令/保留名的档位差异（STOPBGM/LOCALF/VARS，归 Engine Profile）；
#   A4 未知 fork 不兼容 无参考源码、原版四树同拒（净不可修）；
#   OK                无 A 类失败证据（不保证能出包：C/B 类失败不归这里）。
#
# 判定优先级 A4 > A2 > A1 > A3 > OK（lead 2026-12-01 定）：A4 是「无锚/原版同拒」的阻塞项，
# 只要存在就表示该 port 净不可修；但 notes/actions 必须列全其它可动作项（A1 补层、A2 shim、
# A3 档位），不丢信息。
#
# 三个输入面：
#   1. erbcc 编译日志（GBK/UTF-8 自适应）：build_all.py 每换一个引擎档就写一段
#      「===== HH:MM:SS <id> profile=<档> =====」+「编译：文件 …」+「编译失败 N 条…」；
#      本实现解析出每次尝试的失败条目，取「解析失败切片最少」的那次作为残留面（最终阻塞）。
#   2. exe 原生符号探针（batch/probe_exe.py，ASCII + UTF-16LE）：符号命中定制引擎即 A2 证据；
#      与 stock 引擎 exe 的符号集求差，避免把基础引擎自带符号误判成定制扩展。
#   3. 跨语料定义索引（本文件内建，一次全量扫描）：符号在任一语料里有 #DIM/#DIMS/#FUNCTION/
#      @函数 定义即 A1 证据（并给出 语料:文件:行号）。
#
# 证据口径（不脑补）：
#   - STOPBGM/PLAYBGM/SETBGMVOLUME/PLAYSOUND/TRYCALLFORMF/UPDATECHECK/SETVAR/GETVARS 在
#     cs/em/skia 有、v24 无（research/eremuera.md §5.1，lane-12 四树取证）；
#   - LOCALF 仅 skia（§5.2）；ArgSubscriptOnlyConst 四树同拒（§5.3）；
#   - 保留名冲突 = 参考树既有拒绝（cs Lang.VarNameAlreadyUsedInternalInstruction；
#     v24 IdentifierDictionary 内联日文），归 A3 档位/保留名表（lane-05/06）。
#   - “0.22.27201” 是 .NET 单文件 bundle 的 assembly fileVersion，不是引擎版本（lane-09 核实），
#     见 A4_EVIDENCE_CORRECTION。

SCHEMA_PREFLIGHT = 1

# 失败条目数上限（日志本身只列前 50 条；undefined_symbols 也做同样的上界，避免 JSON 过大）
MAX_UNDEFINED_ENTRIES = 400
MAX_BLOCKERS = 24
MAX_ACTIONS = 30
MAX_NATIVE_SYMBOLS = 200

SKIP_DIRS = {".git", ".gradle", ".kotlin", "__pycache__"}
CORPUS_SKIP_NAMES = {"__pycache__", "eratw-save"}

# A 类判定优先级（lead 2026-12-01 定：A4 > A2 > A1 > A3 > OK）
A_CLASS_ORDER = ("A4", "A2", "A1", "A3")

A4_EVIDENCE_CORRECTION = (
    "A4 判定口径见 C:/DSH/compat-series/verify/ATTRIBUTION-CORRECTION.md 的"
    "「0.22 非公开 fork 说明」节（lane-12 维护）：0.22.27201 是 .NET 单文件 bundle 的 "
    "assembly fileVersion（形如 \"fileVersion\": \"2.0.22.27201\"，eraFL / eraOCG2 / "
    "eraTW4.981 skia / 魔王改版 / eratohoymaem 等现代单文件构建里都有），不是引擎版本；"
    "实测 PE FileVersion Rorona 的 Emuera开始游戏.exe = 1.824.0.0、eraMegaten 的 Emuera.exe = 0.2.6.0。"
    "本预检 A4 只按「无锚 / 原版四树同拒」判定，不引用 0.22 引擎族口径。"
)

# erbcc 编译日志编码面（GBK 是 EraPorter 在中文 Windows 上的实际编码，UTF-8 用于其他来源）
LOG_ENCODINGS = ("utf-8-sig", "utf-8", "gbk", "cp932")

ATTEMPT_HEADER_RE = re.compile(r"^={3,}\s+(\d{2}:\d{2}:\d{2})\s+(\S+)\s+profile=(\S+)\s+={3,}\s*$")
# 2026-12-01 起 build_all 换了日志格式：分隔线 + "[<id>] 档位尝试 N/M：<profile>"（缩进/无缩进都容忍）
ATTEMPT_HEADER_V2_RE = re.compile(
    r"^[ \t]*\[(?P<game>[^\]]+)\]\s*档位尝试\s*(?P<attempt>\d+)\s*/\s*(?P<total>\d+)\s*[：:]\s*(?P<profile>\S+)\s*$")
STARTED_AT_V2_RE = re.compile(r"^\[build_all\]\s+\S+\s+开始\s+(\S+)\s*$")
COMPILE_MODE_RE = re.compile(r"^\s*编译档：\s*(\S+)")
COMPILE_SUMMARY_RE = re.compile(
    r"^\s*编译：文件\s+(\d+)\s+切片\s+(\d+)\s+成功\s+(\d+)\s+失败\s+(\d+)\s+解析失败切片\s+(\d+)")
FAIL_BLOCK_RE = re.compile(r"^\s*编译失败\s+(\d+)\s+条")
ENTRY_HEAD_RE = re.compile(r"^ {2,}(?P<file>.+?):(?P<line>\d+)\s+(?P<rest>.*)$")
PARSE_ERR_PREFIX_RE = re.compile(r"^语句解析错误\([^)]*\)(?:([^:：]*):)?\s*(.*)$")
INNER_PARSE_ERR_RE = re.compile(r"^解析错误\([^)]*\):\s*(.*)$")
UNDEF_RE = re.compile(r"未定义的标识符 '([^']+)'")
RESERVED_RE = re.compile(r'变量名["“]([^"”]+)["”]为Emuera所使用的变量')
RESERVED_EMPTY_RE = re.compile(r"变量名不能为空")
ARG_SUBSCRIPT_RE = re.compile(r"ArgSubscriptOnlyConst|参数下标必须指定为一个常量")
ARG_CANONLY_RE = re.compile(r"ArgCanOnlyAssignableVar|形参只能是可赋值变量")
BRACE_NUMERIC_RE = re.compile(r"\{\s*\} 内的表达式不是数值型")
UNTERMINATED_RE = re.compile(r"閉じられていません")
UNKNOWN_SYNTAX_RE = re.compile(r"无法识别的语法")

# 档位能力（命令）：命中即 A3，note 里带「哪档支持/哪档缺」的证据口径。
DIALECT_COMMANDS = {
    "STOPBGM": "档位能力：em_ee/snake/cs 支持、v24 缺（research/eremuera.md §5.1）",
    "PLAYBGM": "档位能力：em_ee/snake/cs 支持、v24 缺（§5.1）",
    "SETBGMVOLUME": "档位能力：em_ee/snake/cs 支持、v24 缺（§5.1 同族）",
    "SETSOUNDVOLUME": "档位能力：em_ee/snake/cs 支持、v24 缺（§5.1 同族）",
    "PLAYSOUND": "档位能力：em_ee/snake/cs 支持、v24 缺（§5.1 同族）",
    "PAUSE": "档位能力：em_ee/snake/cs 支持、v24 缺（§5.1 同族 BGM 命令）",
    "LOCALFSIZE": "档位能力：仅 skia 档（§5.2 LOCALF 配套语句）",
    "TRYCALLFORMF": "档位能力：em/snake 有、v24 缺（lane-12 四树 grep）",
    "UPDATECHECK": "档位能力：em/snake 有、v24 缺（lane-12 四树 grep）",
    "SETVAR": "档位能力：em/snake 有、v24 缺（lane-12 四树 grep）",
    "GETVARS": "档位能力：em/snake 有、v24 缺（lane-12 四树 grep）",
}

RESERVED_NAME_HINT = (
    "保留名/内建名冲突：参考树同样把内建变量/命令名判为用户变量非法"
    "（cs Lang.VarNameAlreadyUsedInternalInstruction Lang.cs:3682；"
    "v24 IdentifierDictionary.cs:288-310）"
)

# A4 构造：无锚或参考四树同拒 ⇒ 净不可修（note 里给锚点/无锚说明）。
A4_CONSTRUCTS = {
    # 注意：ArgCanOnlyAssignableVar 不是 A4 证据（lane-09 2026-12-01 订正）：参考树
    # em/ErbLoader.cs:610 是「先 Restructure 再判 is VariableTerm」——表达式归约里括号不产生
    # 节点，(ARG:0) Restructure 后即 VariableTerm ⇒ 参考族**接受** @FN,(ARG:0)；cs :714-726 /
    # skia :664-691 同形。Kotera 旧解析器缺这一步（lane-06b LineParser 补丁已对齐，A/B 实测：
    # 未打补丁 exit1/1 解析失败 → 打补丁 exit0/0，erbc sha256 7bc0de07…）。
    "arg_subscript_only_const": (
        "ArgSubscriptOnlyConst",
        "形参下标必须是常量；参考四树同拒"
        "（cs ErbLoader.cs:775 / em :617 / skia :690；v24 内联日文 ErbLoader.cs:554-559）"),
    "brace_non_numeric": (
        "{ } 内表达式不是数值型",
        "参考四树同拒（cs Lang.cs:1162 式の結果が数値ではありません / v24 ExpressionParser.cs:157）"),
    "string_unterminated": (
        "字符串引号未闭合",
        "无锚：四棵参考树无对应方言证据"),
    "unknown_syntax": (
        "无法识别的语法",
        "无锚：参考四树无对应该构造的证据"),
    "function_prototype": (
        "@函数名(形参) 原型写法",
        "无锚：参考四树函数定义形如 @名, 形参（带括号原型无证据）"),
    "other_parse_error": (
        "其它解析错误",
        "无锚"),
    "unresolved_symbol": (
        "未定义标识符（exe 未命中且语料无定义）",
        "无锚：既非缺层也非原生扩展"),
    "engine_builtin_symbol": (
        "未定义标识符在基础引擎 exe 里存在",
        "B 类引擎缺口（非 A2 定制扩展）：基础引擎 exe 已含该符号"),
}


# ------------------------------------------------------------------ 编译日志

def _decode_text(data: bytes) -> tuple:
    """日志解码：逐行自适应（UTF-8(BOM)/UTF-8/GBK/CP932 → latin-1 兜底），返回 (text, enc)。

    为什么逐行：真实 build.log 是 gradle 输出与工具输出拼接，同一份文件里既有 GBK 段
    （中文 Windows 控制台）又有 UTF-8 段（脚本自己的 print）；整文件单编码解码会在混编处
    抛异常退到 latin-1，把「编译：文件 …」这类关键字一起打碎，摘要行就再也匹配不到了。
    """
    lines = []
    used = set()
    for raw in data.split(b"\n"):
        raw = raw.rstrip(b"\r")
        text = None
        for enc in LOG_ENCODINGS:
            try:
                text = raw.decode(enc)
                used.add(enc)
                break
            except UnicodeDecodeError:
                continue
        if text is None:
            text = raw.decode("latin-1", "replace")
            used.add("latin-1")
        lines.append(text)
    return "\n".join(lines), "+".join(sorted(used))


def parse_compile_log(path: str) -> dict:
    """解析 build_all.py 的 build.log：每次编译尝试的摘要 + 失败条目（纯只读）。"""
    with open(os.path.abspath(path), "rb") as fh:
        text, encoding = _decode_text(fh.read())
    lines = text.splitlines()
    attempts = []
    current = None
    in_block = False
    started_at = ""
    for line in lines:
        sm = STARTED_AT_V2_RE.match(line)
        if sm:
            started_at = sm.group(1)
        m = ATTEMPT_HEADER_RE.match(line)
        if m:
            current = {
                "index": len(attempts),
                "started_at": m.group(1),
                "log_game_id": m.group(2),
                "profile": m.group(3),
                "attempt_no": len(attempts) + 1,
                "attempt_total": None,
                "compile_mode": "",
                "files": None, "slices": None, "success": None, "failed": None,
                "parse_failed_slices": None, "failure_entries_reported": None,
                "entries": [],
            }
            attempts.append(current)
            in_block = False
            continue
        m = ATTEMPT_HEADER_V2_RE.match(line)
        if m:
            current = {
                "index": len(attempts),
                "started_at": started_at,
                "log_game_id": m.group("game"),
                "profile": m.group("profile"),
                "attempt_no": int(m.group("attempt")),
                "attempt_total": int(m.group("total")),
                "compile_mode": "",
                "files": None, "slices": None, "success": None, "failed": None,
                "parse_failed_slices": None, "failure_entries_reported": None,
                "entries": [],
            }
            attempts.append(current)
            in_block = False
            continue
        if current is None:
            continue
        cm = COMPILE_MODE_RE.match(line)
        if cm:
            current["compile_mode"] = cm.group(1)
            in_block = False
            continue
        m = COMPILE_SUMMARY_RE.match(line)
        if m:
            current["files"] = int(m.group(1))
            current["slices"] = int(m.group(2))
            current["success"] = int(m.group(3))
            current["failed"] = int(m.group(4))
            current["parse_failed_slices"] = int(m.group(5))
            in_block = False
            continue
        m = FAIL_BLOCK_RE.match(line)
        if m:
            current["failure_entries_reported"] = int(m.group(1))
            in_block = True
            continue
        if in_block:
            if not line.startswith("  "):
                in_block = False
                continue
            entry = _parse_failure_entry(line)
            if entry is not None:
                current["entries"].append(entry)
    attempts = [a for a in attempts if a.get("parse_failed_slices") is not None]
    used_index = None
    if attempts:
        best = min(a["parse_failed_slices"] for a in attempts)
        for a in reversed(attempts):
            if a["parse_failed_slices"] == best:
                used_index = a["index"]
                break
    return {
        "path": os.path.abspath(path),
        "encoding": encoding,
        "line_count": len(lines),
        "attempts": attempts,
        "used_attempt_index": used_index,
    }


def _parse_failure_entry(line: str):
    """把「编译失败 N 条」区块里的一行拆成 {form, file, line, statement, message, source}。"""
    m = ENTRY_HEAD_RE.match(line)
    if not m:
        return None
    try:
        line_no = int(m.group("line"))
    except ValueError:
        return None
    file_name = m.group("file").strip()
    rest = m.group("rest").strip()
    if rest.startswith("语句解析错误"):
        head, _, source = rest.partition(" | ")
        statement = ""
        body = head
        pm = PARSE_ERR_PREFIX_RE.match(head)
        if pm:
            statement = (pm.group(1) or "").strip()
            body = (pm.group(2) or "").strip()
        im = INNER_PARSE_ERR_RE.match(body)
        if im:
            body = im.group(1).strip()
        return {"form": "parse_error", "file": file_name, "line": line_no,
                "statement": statement, "message": body, "source": source.strip()}
    if rest.startswith("解析失败"):
        src = rest[len("解析失败"):].strip()
        if src.startswith("|"):
            src = src[1:].strip()
        return {"form": "plain_failure", "file": file_name, "line": line_no,
                "statement": "", "message": "", "source": src}
    if "切片含解析失败行" in rest:
        fm = re.search(r"@(\S*)\s+切片含解析失败行", rest)
        return {"form": "failed_slice", "file": file_name, "line": line_no,
                "statement": fm.group(1) if fm else "",
                "message": "切片含解析失败行（函数不可用）", "source": ""}
    return None


def _format_compile_log(log: dict) -> list:
    """人读：编译日志摘要（尝试次数/各档解析失败切片/列出的失败条目数）。"""
    if not isinstance(log, dict) or log.get("error"):
        return ["日志读取失败：%s" % (log or {}).get("error", "无日志")]
    lines = ["日志 %s（编码 %s / %d 行）"
             % (os.path.basename(log.get("path", "?")), log.get("encoding"), log.get("line_count", 0))]
    attempts = log.get("attempts") or []
    if not attempts:
        lines.append("未解析到编译尝试（缺「编译：文件 …」摘要行）")
    for a in attempts:
        lines.append("  尝试 #%d profile=%s%s：文件 %s / 解析失败切片 %s / 报告失败条目 %s（列出 %s）"
                     % (a.get("index"), a.get("profile"),
                        ("（档位 %s）" % a["compile_mode"]) if a.get("compile_mode") else "",
                        a.get("files"), a.get("parse_failed_slices"),
                        a.get("failure_entries_reported"), len(a.get("entries") or [])))
    return lines


# ------------------------------------------------------------------ 失败条目归类

def _first_token(line: str) -> str:
    text = (line or "").strip()
    return text.split(None, 1)[0] if text else ""


def classify_failure_entry(entry: dict):
    """把一条失败条目归到 A1/A2/A3/A4 之一（undefined_identifier 的 A1/A2/A4 需后续解析）。"""
    if not entry or entry.get("form") == "failed_slice":
        return None
    form = entry.get("form")
    message = entry.get("message") or ""
    source = entry.get("source") or ""
    site = {"file": entry.get("file"), "line": entry.get("line"), "source": source[:200]}
    if form == "parse_error":
        m = UNDEF_RE.search(message)
        if m:
            return {"kind": "undefined_identifier", "symbol": m.group(1), "lane": "?",
                    "site": site}
        m = RESERVED_RE.search(message)
        if m:
            return {"kind": "reserved_name", "symbol": m.group(1), "lane": "A3",
                    "hint": RESERVED_NAME_HINT, "site": site}
        if RESERVED_EMPTY_RE.search(message):
            return {"kind": "reserved_name_empty", "symbol": "", "lane": "A3",
                    "hint": "保留名被内建 token 消费后判空（VARS 案同型）", "site": site}
        if ARG_SUBSCRIPT_RE.search(message):
            return {"kind": "arg_subscript_only_const", "symbol": _first_token(source),
                    "lane": "A4", "site": site}
        if ARG_CANONLY_RE.search(message):
            # 参考族接受括号形参（em ErbLoader.cs:610 Restructure 后判 VariableTerm）：这不是
            # 语料/档位/原生扩展问题，而是 Kotera 旧解析器缺「表达式层括号归约」一步；lane-06b
            # 已修（A/B：未修 exit1/1 失败 → 已修 exit0/0）。归「引擎侧已修」，不算 A 类。
            return {"kind": "engine_parser_fixed", "symbol": _first_token(source),
                    "lane": "I",
                    "hint": "参考族接受括号形参（em ErbLoader.cs:610 先 Restructure 再判 "
                            "VariableTerm；cs :714-726 / skia :664-691 同形）；Kotera 旧解析器缺该步，"
                            "lane-06b LineParser 补丁已对齐（unpatched exit1/1 解析失败 → "
                            "patched exit0/0，erbc sha256 7bc0de07…）",
                    "site": site}
        if BRACE_NUMERIC_RE.search(message):
            return {"kind": "brace_non_numeric", "symbol": _first_token(source),
                    "lane": "A4", "site": site}
        if UNTERMINATED_RE.search(message):
            return {"kind": "string_unterminated", "symbol": _first_token(source),
                    "lane": "A4", "site": site}
        if UNKNOWN_SYNTAX_RE.search(message):
            token = _first_token(source)
            if token.upper() in DIALECT_COMMANDS:
                return {"kind": "unknown_command", "symbol": token, "lane": "A3",
                        "hint": DIALECT_COMMANDS[token.upper()], "site": site}
            return {"kind": "unknown_syntax", "symbol": token, "lane": "A4", "site": site}
        return {"kind": "other_parse_error", "symbol": "", "lane": "A4", "site": site}
    # plain_failure：日志没给具体消息，只能看被拒的源码行
    stripped = source.lstrip()
    if stripped.startswith("@"):
        return {"kind": "function_prototype", "symbol": _first_token(stripped[1:]),
                "lane": "A4", "site": site}
    token = _first_token(source)
    if token.upper() in DIALECT_COMMANDS:
        return {"kind": "unknown_command", "symbol": token, "lane": "A3",
                "hint": DIALECT_COMMANDS[token.upper()], "site": site}
    if token:
        return {"kind": "unknown_syntax", "symbol": token, "lane": "A4", "site": site}
    return {"kind": "other_parse_error", "symbol": "", "lane": "A4", "site": site}


# ------------------------------------------------------------------ 定义索引（跨语料）

DECL_LINE_RE = re.compile(rb"(?m)^[ \t]*(?:#[A-Za-z]|@)")
DECLARE_HEAD_RE = re.compile(
    r"^#\s*(DIM|DIMS|DIMF|DIMSF|GLOBAL|GLOBALS|SAVEDATA|SAVEDATAS|FUNCTION|FUNCTIONS|DEFINE)\b(.*)$",
    re.I)
DIM_MODIFIERS = {"const", "savedata", "dynamic", "global", "ref", "static"}
DECL_NAME_RE = re.compile(r"^[^\s,=\[\]\(\)#;%，%]+")
AT_FUNC_RE = re.compile(r"^@\s*([^\s,\(\)]+)")
TR_TOKEN_BYTES_RE = re.compile(
    rb"(?<![A-Za-z0-9_])(TR_[A-Za-z0-9_]+|[A-Za-z][A-Za-z0-9_]*_TR)(?![A-Za-z0-9_])")
MAX_DEFS_PER_SYMBOL = 4


def _decode_corpus_bytes(raw: bytes) -> str:
    """语料行解码：ASCII 快路径 → UTF-8 → CP932（日文语料主流）→ GBK → latin-1 兜底。"""
    if raw.isascii():
        return raw.decode("ascii")
    for enc in ("utf-8", "cp932", "gbk"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("latin-1", "replace")


def _walk_corpus_files(directory: str):
    """递归遍历 .erb/.erh（scandir 栈，跳过 .git 等）。"""
    stack = [directory]
    while stack:
        cur = stack.pop()
        try:
            with os.scandir(cur) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            if entry.name not in SKIP_DIRS:
                                stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False) and \
                                entry.name.lower().endswith((".erb", ".erh")):
                            yield entry.path
                    except OSError:
                        continue
        except OSError:
            continue


def discover_corpus_roots(base: str) -> list:
    """发现 base 下一层里「有 ERB 或 data/ERB」的语料根 → [(root_id, abs_root, erb_subdir)]。"""
    roots = []
    if not os.path.isdir(base):
        return roots
    for name in sorted(os.listdir(base)):
        path = os.path.join(base, name)
        if not os.path.isdir(path) or name in SKIP_DIRS or name in CORPUS_SKIP_NAMES:
            continue
        if os.path.isdir(os.path.join(path, "ERB")):
            roots.append((name, path, "ERB"))
        elif os.path.isdir(os.path.join(path, "data", "ERB")):
            roots.append((name, path, "data/ERB"))
    return roots


def build_definition_index(roots, collect_tr_usage: bool = True) -> tuple:
    """一次全量扫描：符号定义索引 + TR 族使用点。

    索引形如 {UPPER_NAME: [(root_id, rel_path, line, kind, name), ...]}；
    TR 族使用点形如 {root_id: {token: [(rel_path, line), ...]}}（每 token 至多 8 条）。

    实现要点：只对「行首是 # 或 @」的声明行做解析（1M 行量级），行号用增量换行计数
    （data.count 只数相邻匹配之间的缝隙，整体线性）；声明行按 ASCII 快路径解码。
    """
    started = time.time()
    index = {}
    tr_usage = {}
    file_count = 0
    for rid, root, sub in roots:
        base = os.path.join(root, sub)
        usage = tr_usage.setdefault(rid, {})
        for path in _walk_corpus_files(base):
            file_count += 1
            try:
                with open(path, "rb") as fh:
                    data = fh.read()
            except OSError:
                continue
            rel = os.path.relpath(path, root).replace(os.sep, "/")
            # 语料实况有 UTF-8 BOM（首个 @函数/#DIM 行会被 BOM 顶掉），先削掉再按行首匹配。
            if data.startswith(b"\xef\xbb\xbf"):
                data = data[3:]
            elif data.startswith(b"\xff\xfe") or data.startswith(b"\xfe\xff"):
                try:
                    data = data.decode("utf-16").encode("utf-8")
                except UnicodeDecodeError:
                    pass
            if collect_tr_usage and (b"TR_" in data or b"_TR" in data) and \
                    TR_TOKEN_BYTES_RE.search(data):
                prev_tr = 0
                tr_line = 1
                for tm in TR_TOKEN_BYTES_RE.finditer(data):
                    tr_line += data.count(b"\n", prev_tr, tm.start())
                    prev_tr = tm.start()
                    token = tm.group(0).decode("ascii", "replace")
                    bucket = usage.setdefault(token, [])
                    if len(bucket) < 32:
                        bucket.append((rel, tr_line))
            prev = 0
            line_no = 1
            for m in DECL_LINE_RE.finditer(data):
                line_no += data.count(b"\n", prev, m.start())
                prev = m.start()
                end = data.find(b"\n", m.start())
                if end < 0:
                    end = len(data)
                text = _decode_corpus_bytes(data[m.start():end].rstrip(b"\r")).strip()
                if not text:
                    continue
                name = None
                kind = None
                if text.startswith("#"):
                    dm = DECLARE_HEAD_RE.match(text)
                    if dm:
                        kind = dm.group(1).upper()
                        tokens = dm.group(2).strip().split()
                        while tokens and tokens[0].lower() in DIM_MODIFIERS:
                            tokens.pop(0)
                        if tokens:
                            nm = DECL_NAME_RE.match(tokens[0])
                            if nm:
                                name = nm.group(0)
                elif text.startswith("@"):
                    fm = AT_FUNC_RE.match(text)
                    if fm:
                        name = fm.group(1)
                        kind = "FUNC"
                if not name or name.startswith("%"):
                    continue
                key = name.upper()
                record = (rid, rel, line_no, kind, name)
                bucket = index.get(key)
                if bucket is None:
                    index[key] = [record]
                elif len(bucket) < MAX_DEFS_PER_SYMBOL:
                    bucket.append(record)
    return index, tr_usage, {
        "roots": len(roots), "files": file_count, "symbols": len(index),
        "elapsed_ms": int((time.time() - started) * 1000),
    }


def load_or_build_definition_index(roots, cache_path: str = "", refresh: bool = False):
    """带磁盘缓存的建索引（缓存约 50MB JSON；命中时省掉一次全量扫描）。"""
    roots_key = [[r[0], r[1], r[2]] for r in roots]
    if cache_path and not refresh and os.path.isfile(cache_path):
        try:
            with open(cache_path, "r", encoding="utf-8") as fh:
                cached = json.load(fh)
            if cached.get("schema") == 1 and cached.get("roots") == roots_key:
                index = {k: [tuple(x) for x in v] for k, v in (cached.get("index") or {}).items()}
                tr_usage = {k: {t: [tuple(s) for s in v] for t, v in (usage or {}).items()}
                            for k, usage in (cached.get("tr_usage") or {}).items()}
                return index, tr_usage, (cached.get("stats") or {}), True
        except (OSError, ValueError):
            pass
    index, tr_usage, stats = build_definition_index(roots)
    if cache_path:
        try:
            parent = os.path.dirname(os.path.abspath(cache_path))
            if parent:
                os.makedirs(parent, exist_ok=True)
            payload = {
                "schema": 1,
                "roots": roots_key,
                "index": {k: [list(x) for x in v] for k, v in index.items()},
                "tr_usage": {k: {t: [list(s) for s in v] for t, v in usage.items()}
                             for k, usage in tr_usage.items()},
                "stats": stats,
            }
            with open(cache_path, "w", encoding="utf-8", newline="\n") as fh:
                json.dump(payload, fh, ensure_ascii=False)
        except OSError:
            pass
    return index, tr_usage, stats, False


# ------------------------------------------------------------------ exe 探针桥接

def probe_exe_root(game_root: str, recursive: bool = True) -> dict:
    """调用同目录 probe_exe.py 的 probe_game_root（importlib 加载，避免包路径依赖）。"""
    probe_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probe_exe.py")
    if not os.path.isfile(probe_path):
        raise RuntimeError("缺少同目录探针脚本：%s" % probe_path)
    import importlib.util

    spec = importlib.util.spec_from_file_location("eraporter_probe_exe", probe_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.probe_game_root(game_root, recursive=recursive)


def _merge_probes(base: dict, extra: dict) -> dict:
    """把外层游戏根的 exe 探针并进来（eraMegaten 的 data/ 只是数据面，引擎 exe 在外层）。"""
    if not isinstance(base, dict) or base.get("error"):
        return extra if isinstance(extra, dict) and not extra.get("error") else base
    if not isinstance(extra, dict) or extra.get("error"):
        return base
    seen = {(e.get("name"), e.get("path")) for e in base.get("exes", [])}
    exes = list(base.get("exes", []))
    for exe in extra.get("exes", []):
        key = (exe.get("name"), exe.get("path"))
        if key in seen:
            continue
        exe = dict(exe)
        exe["label"] = "%s@parent" % (exe.get("name") or "exe")
        exes.append(exe)
        for token, hits in (exe.get("symbols") or {}).items():
            bucket = base.setdefault("symbols", {}).setdefault(token, [])
            for hit in hits:
                if len(bucket) < 4:
                    bucket.append({"exe": exe["label"], "encoding": hit["encoding"],
                                   "offset": hit["offset"]})
    base["exes"] = exes
    fam = base.get("tr_family") or {}
    extra_fam = extra.get("tr_family") or {}
    prefixes = sorted(set(fam.get("tr_prefix", [])) | set(extra_fam.get("tr_prefix", [])))
    suffixes = sorted(set(fam.get("tr_suffix", [])) | set(extra_fam.get("tr_suffix", [])))
    base["tr_family"] = {"tr_prefix": prefixes, "tr_suffix": suffixes}
    base["counts"] = {
        "exes": len([e for e in exes if "error" not in e]),
        "tokens": len(base.get("symbols") or {}),
        "tr_family": len(prefixes) + len([s for s in suffixes if s not in prefixes]),
        "elapsed_ms": (base.get("counts") or {}).get("elapsed_ms", 0)
                      + (extra.get("counts") or {}).get("elapsed_ms", 0),
    }
    return base


STOCK_EXE_RE = re.compile(r"(?i)^emuera(1824|\.net|\+|_skia|_lazy| )")


def _stock_symbols(probe: dict) -> set:
    """基础引擎（stock）exe 的符号并集：用来把「定制引擎新增」与「基础引擎自带」区分开。"""
    out = set()
    for exe in (probe or {}).get("exes", []):
        if "error" in exe:
            continue
        if STOCK_EXE_RE.match(exe.get("name") or ""):
            out |= set((exe.get("symbols") or {}).keys())
    return out


def _probe_summary(probe: dict) -> dict:
    """把探针全量 symbols 剥掉，只留摘要（写进 preflight JSON 的 diagnostics）。"""
    if not probe or probe.get("error"):
        return {"error": (probe or {}).get("error", "no probe")}
    return {
        "counts": probe.get("counts"),
        "tr_family": probe.get("tr_family"),
        "exes": [{
            "name": e.get("name"), "label": e.get("label"), "bytes": e.get("bytes"),
            "file_version": e.get("file_version"), "token_count": e.get("token_count"),
            "tr_prefix": (e.get("candidates") or {}).get("tr_prefix"),
            "tr_suffix": (e.get("candidates") or {}).get("tr_suffix"),
            "bundle_file_versions": (e.get("evidence") or {}).get("bundle_file_versions"),
        } for e in probe.get("exes", [])],
    }


def _probe_or_none(scan: dict) -> dict:
    probe = scan.get("probe")
    if not isinstance(probe, dict) or probe.get("error"):
        return None
    return probe


# ------------------------------------------------------------------ 未定义符号解析

def _resolve_undefined_symbol(symbol: str, source: str, probe=None, def_index=None,
                              stock_symbols=None) -> tuple:
    """一个未定义标识符 → (lane, evidence)。

    证据顺序（对应 lead 的 A 类定义）：
    - 定义在语料里（自身/同源）⇒ A1（层没收进来）；
    - 语法位置是 @函数名(形参) 原型 ⇒ A4（无锚，原版不是这个写法）；
    - 命中定制 exe 且无定义 ⇒ A2（原生扩展）；命中但属 stock 基础引擎 ⇒ A4（B 类引擎缺口）；
    - 都没有 ⇒ A4（unresolved，无锚）。
    """
    key = (symbol or "").upper()
    defs = (def_index or {}).get(key) or []
    exe_hits = []
    if probe:
        exe_hits = probe.get("symbols", {}).get(symbol) or probe.get("symbols", {}).get(key) or []
    if (source or "").lstrip().startswith("@"):
        return "A4", {"construct": "function_prototype", "defs": defs[:2], "exe": exe_hits[:2]}
    if defs:
        return "A1", {"defs": defs[:4], "exe": exe_hits[:2]}
    if exe_hits:
        if stock_symbols and (symbol in stock_symbols or key in stock_symbols):
            return "A4", {"construct": "engine_builtin_symbol", "exe": exe_hits[:4]}
        return "A2", {"exe": exe_hits[:4]}
    return "A4", {"construct": "unresolved_symbol", "defs": [], "exe": []}


def _format_defs(defs) -> str:
    parts = []
    for d in (defs or [])[:3]:
        if isinstance(d, dict):
            parts.append("%s:%s:%s(%s)" % (d.get("root"), d.get("file"), d.get("line"), d.get("kind")))
        elif isinstance(d, (list, tuple)) and len(d) >= 4:
            parts.append("%s:%s:%s(%s)" % (d[0], d[1], d[2], d[3]))
    return "；".join(parts)


def _format_exe_hits(hits) -> str:
    parts = []
    for h in (hits or [])[:3]:
        if isinstance(h, dict):
            parts.append("%s(%s@%s)" % (h.get("exe"), h.get("encoding"), h.get("offset")))
    return "；".join(parts)


# ------------------------------------------------------------------ 分诊主函数

def triage_compile_log(log_parse, game_id: str = "", own_root_ids=(), probe=None,
                       def_index=None, tr_usage=None, stock_symbols=None) -> dict:
    """编译日志 + 定义索引 + exe 探针 → A 类分诊结果（lead 2026-12-01 定的字段面）。"""
    result = {
        "classification": "OK", "fixable": True,
        "blockers": [], "actions": [],
        "undefined_symbols": [], "native_symbols": [], "needs_compat_layer": [],
        "notes": [], "failure_classes": {}, "attempts": [],
        "a1_symbols": {}, "a2_symbols": {}, "a3_items": [], "a4_items": [],
    }
    has_log = isinstance(log_parse, dict) and not log_parse.get("error") and \
        bool(log_parse.get("attempts"))
    attempts = (log_parse or {}).get("attempts") if has_log else []
    if has_log:
        result["attempts"] = [{
            "index": a.get("index"), "profile": a.get("profile"), "files": a.get("files"),
            "compile_mode": a.get("compile_mode") or "",
            "parse_failed_slices": a.get("parse_failed_slices"),
            "failure_entries_reported": a.get("failure_entries_reported"),
            "entries_listed": len(a.get("entries") or []),
        } for a in attempts]
        used_index = log_parse.get("used_attempt_index")
        if isinstance(used_index, int) and 0 <= used_index < len(attempts):
            used = attempts[used_index]
        else:
            used = min(attempts, key=lambda a: (a.get("parse_failed_slices") or 0, a.get("index") or 0))
    else:
        # 日志缺失（并行 lane 正在重写 out/、或该款从未跑过）：仍用语料 TR 族补扫 + exe 探针
        # 给出 A1/A2 证据，避免「没日志就一律 OK」把已知缺层符号漏掉。
        reason = (log_parse or {}).get("error", "无 build.log")
        result["notes"].append(
            "无可用编译日志（%s）：A 类分诊改用「语料 TR 族补扫 + exe 探针」两个证据面，"
            "classification 只覆盖这两个面（打包/编码等其它失败面不在此列）" % reason)
        used = {}

    classes = {}
    undefined_sites = []
    for entry in used.get("entries") or []:
        cls = classify_failure_entry(entry)
        if cls is None:
            continue
        kind = cls["kind"]
        slot = classes.setdefault(kind, {
            "kind": kind, "lane": cls.get("lane", ""), "count": 0,
            "symbols": {}, "samples": [], "hint": cls.get("hint", ""),
        })
        slot["count"] += 1
        symbol = cls.get("symbol") or ""
        if symbol:
            slot["symbols"][symbol] = slot["symbols"].get(symbol, 0) + 1
        if len(slot["samples"]) < 6:
            slot["samples"].append({"file": entry.get("file"), "line": entry.get("line"),
                                    "source": (entry.get("source") or "")[:160],
                                    "message": (entry.get("message") or "")[:200]})
        if kind == "undefined_identifier" and symbol:
            undefined_sites.append((symbol, entry.get("file"), entry.get("line"),
                                    entry.get("source") or ""))
    seen = set()
    unique_sites = []
    for item in undefined_sites:
        key = (item[0], item[1], item[2])
        if key in seen:
            continue
        seen.add(key)
        unique_sites.append(item)

    a1, a2, a4_extra = {}, {}, []
    resolved = set()
    for symbol, file_name, line_no, source in unique_sites:
        lane, evidence = _resolve_undefined_symbol(symbol, source, probe, def_index, stock_symbols)
        resolved.add(symbol.upper())
        if len(result["undefined_symbols"]) < MAX_UNDEFINED_ENTRIES:
            result["undefined_symbols"].append({"file": file_name, "line": line_no, "symbol": symbol})
        if lane == "A1":
            rec = a1.setdefault(symbol, {"symbol": symbol, "defs": evidence.get("defs", []),
                                         "sections": []})
            rec["sections"].append({"file": file_name, "line": line_no})
        elif lane == "A2":
            rec = a2.setdefault(symbol, {"symbol": symbol, "exe": evidence.get("exe", []),
                                         "sections": []})
            rec["sections"].append({"file": file_name, "line": line_no})
        else:
            a4_extra.append({"kind": evidence.get("construct", "unresolved_symbol"),
                             "symbol": symbol,
                             "site": {"file": file_name, "line": line_no}})

    # 语料侧 TR 族补扫：日志只列前 50 条，TR_*/_TR 是 A2 的主要形态，用定义索引补齐清单。
    tr_unresolved = []
    undefined_seen = {(item["symbol"], item["file"], item["line"])
                      for item in result["undefined_symbols"]}
    if tr_usage:
        own = {}
        for rid in (own_root_ids or ()):
            for token, sites in (tr_usage.get(rid) or {}).items():
                bucket = own.setdefault(token, [])
                for site in sites:
                    if len(bucket) < 32:
                        bucket.append(site)
        for token, sites in sorted(own.items()):
            key = token.upper()
            if key in resolved:
                continue
            if def_index and def_index.get(key):
                continue
            lane, evidence = _resolve_undefined_symbol(token, "", probe, def_index, stock_symbols)
            if lane == "A2":
                rec = a2.setdefault(token, {"symbol": token, "exe": evidence.get("exe", []),
                                            "sections": [], "source": "corpus_scan"})
                for site in sites:
                    rec["sections"].append({"file": site[0], "line": site[1]})
                # 日志只列前 50 条，语料补扫的使用点也进 undefined_symbols（给 lane-10 定量）
                for site in sites:
                    dedupe = (token, site[0], site[1])
                    if dedupe in undefined_seen:
                        continue
                    undefined_seen.add(dedupe)
                    if len(result["undefined_symbols"]) < MAX_UNDEFINED_ENTRIES:
                        result["undefined_symbols"].append(
                            {"file": site[0], "line": site[1], "symbol": token})
            else:
                tr_unresolved.append({"symbol": token, "sites": sites[:3]})

    # A3 / A4 聚合
    a3_items = []
    a4_agg = {}
    for kind, slot in classes.items():
        lane = slot.get("lane")
        if lane == "A3":
            if slot["symbols"]:
                for symbol, count in sorted(slot["symbols"].items()):
                    a3_items.append({"class": "A3", "symbol": symbol, "count": count,
                                     "kind": kind, "hint": slot.get("hint", ""),
                                     "samples": slot["samples"][:3]})
            else:
                a3_items.append({"class": "A3", "symbol": "", "count": slot["count"],
                                 "kind": kind, "hint": slot.get("hint", ""),
                                 "samples": slot["samples"][:3]})
        elif lane == "A4":
            item = a4_agg.setdefault(kind, {"class": "A4", "kind": kind, "count": 0,
                                            "symbols": {}, "samples": []})
            item["count"] += slot["count"]
            for symbol, count in slot["symbols"].items():
                item["symbols"][symbol] = item["symbols"].get(symbol, 0) + count
            item["samples"].extend(slot["samples"][:3])
    for extra in a4_extra:
        kind = extra["kind"]
        item = a4_agg.setdefault(kind, {"class": "A4", "kind": kind, "count": 0,
                                        "symbols": {}, "samples": []})
        item["count"] += 1
        item["symbols"][extra["symbol"]] = item["symbols"].get(extra["symbol"], 0) + 1
        item["samples"].append({"file": extra["site"]["file"], "line": extra["site"]["line"],
                                "source": "未定义的标识符 %s" % extra["symbol"]})
    a4_items = []
    for kind, item in a4_agg.items():
        label, anchor = A4_CONSTRUCTS.get(kind, (kind, "无锚"))
        sample = item["samples"][0] if item["samples"] else {}
        a4_items.append({
            "class": "A4", "kind": kind, "symbol": label, "count": item["count"],
            "evidence": "%s；%s；样本 %s:%s%s"
                        % (anchor, "符号 " + "、".join(sorted(item["symbols"])) if item["symbols"] else "",
                           sample.get("file"), sample.get("line"),
                           (" | " + (sample.get("source") or "")[:120]) if sample.get("source") else ""),
            "samples": item["samples"][:3],
        })

    classification = "OK"
    present = set()
    if a4_items:
        present.add("A4")
    if a2:
        present.add("A2")
    if a1:
        present.add("A1")
    if a3_items:
        present.add("A3")
    for cls in A_CLASS_ORDER:
        if cls in present:
            classification = cls
            break
    result["classification"] = classification
    result["fixable"] = classification != "A4"

    # blockers / actions：判定类进 blockers，其余可动作类进 actions
    a1_items = []
    for symbol, rec in sorted(a1.items()):
        section = rec["sections"][0] if rec["sections"] else {}
        a1_items.append({
            "class": "A1", "symbol": symbol,
            "evidence": "定义 %s；使用 %d 处（%s:%s）"
                        % (_format_defs(rec["defs"]), len(rec["sections"]),
                           section.get("file"), section.get("line")),
            "next_step": "把该定义层合并进 ports/<id>/compat/ 并记录来源与语义（lane-10）",
        })
    a2_items = []
    for symbol, rec in sorted(a2.items()):
        section = rec["sections"][0] if rec["sections"] else {}
        a2_items.append({
            "class": "A2", "symbol": symbol,
            "evidence": "exe 命中 %s；语料 0 定义；使用点 %s:%s"
                        % (_format_exe_hits(rec["exe"]) or "-", section.get("file"), section.get("line")),
            "next_step": "为原生符号写纯 ERB shim（映射语料已有同名/等价函数）或走宿主原生函数通道"
                         "（lane-10 / lane-07）",
        })
    a3_action_items = []
    for item in a3_items:
        hint = item.get("hint") or ""
        a3_action_items.append({
            "class": "A3", "symbol": item.get("symbol") or item.get("kind"),
            "evidence": "%s；%d 处" % (hint, item.get("count", 0)),
            "next_step": "登记进 Engine Profile 能力表（命令/保留名）并加档位门控（lane-05/06）",
        })
    a4_blocker_items = [{"class": "A4", "symbol": item["symbol"],
                         "evidence": "%s；%d 处" % (item["evidence"], item["count"])}
                        for item in a4_items]
    groups = {"A1": a1_items, "A2": a2_items, "A3": a3_action_items, "A4": a4_blocker_items}
    blockers = [{"class": b["class"], "symbol": b["symbol"], "evidence": b["evidence"]}
                for b in groups.get(classification, [])][:MAX_BLOCKERS]
    actions = []
    for cls in A_CLASS_ORDER:
        if cls == classification:
            continue
        for item in groups.get(cls, []):
            if "next_step" in item:
                actions.append({"class": item["class"], "symbol": item["symbol"],
                                "next_step": item["next_step"]})
    result["blockers"] = blockers
    result["actions"] = actions[:MAX_ACTIONS]

    # native_symbols / needs_compat_layer
    native = []
    seen_native = set()
    for symbol, rec in sorted(a2.items()):
        for hit in rec["exe"]:
            key = (hit.get("exe"), symbol, hit.get("encoding"))
            if key in seen_native:
                continue
            seen_native.add(key)
            if len(native) < MAX_NATIVE_SYMBOLS:
                native.append({"exe": hit.get("exe"), "symbol": symbol,
                               "encoding": hit.get("encoding")})
    result["native_symbols"] = native
    result["needs_compat_layer"] = sorted(set(a1.keys()) | set(a2.keys()))
    result["failure_classes"] = {
        kind: {"lane": slot.get("lane"), "count": slot.get("count"),
               "symbols": dict(sorted(slot["symbols"].items())[:20]),
               "samples": slot["samples"][:3]}
        for kind, slot in classes.items()
    }
    result["a1_symbols"] = {k: v["defs"] for k, v in a1.items()}
    result["a2_symbols"] = {k: v["exe"] for k, v in a2.items()}
    result["a3_items"] = a3_items
    result["a4_items"] = a4_items

    # notes（逐类列全，不丢信息）
    notes = result["notes"]
    if has_log:
        notes.append("编译尝试 %d 次：%s"
                     % (len(attempts), " → ".join(
                         "%s(解析失败切片 %s)" % (a.get("profile"), a.get("parse_failed_slices"))
                         for a in attempts)))
        notes.append("残留面取解析失败最少的一次：profile=%s，解析失败切片 %s 个，日志列失败条目 %s 条"
                     % (used.get("profile"), used.get("parse_failed_slices"),
                        len(used.get("entries") or [])))
        modes = sorted({a.get("compile_mode") or "" for a in attempts} - {""})
        if modes:
            degraded = any(mode != "strict" for mode in modes)
            notes.append("编译档：%s%s"
                         % ("、".join(modes),
                            "（非 strict：解析失败切片被降级为入口 THROW 桩并走 allowlist 容忍，"
                            "红点消失不等于净通过）" if degraded else ""))
    if classes:
        notes.append("失败类：%s" % "；".join(
            "%s×%d" % (kind, slot["count"]) for kind, slot in classes.items()))
    engine_fixed = [slot for slot in classes.values()
                    if slot.get("lane") not in ("A1", "A2", "A3", "A4")]
    if engine_fixed:
        notes.append("引擎侧已修（不计 A 类、不参与判定）：%s"
                     % "、".join("%s×%d（%s）"
                                 % (slot["kind"], slot["count"], slot.get("hint", ""))
                                 for slot in engine_fixed))
    if a1:
        notes.append("A1 缺 ERB 层：%s" % "、".join(sorted(a1)))
    if a2:
        notes.append("A2 原生扩展：%s" % "、".join(
            "%s←%s" % (sym, (_format_exe_hits(rec["exe"]) or "-")) for sym, rec in sorted(a2.items())))
    if a3_items:
        notes.append("A3 档位能力：%s" % "、".join(sorted({
            (item.get("symbol") or item.get("kind")) for item in a3_items}))[:400])
    if a4_items:
        notes.append("A4 未知 fork 不兼容：无参考源码/原版同拒，净不可修（原「0.22 fork」口径已订正，"
                     "见 a4_evidence_correction）")
    if tr_unresolved:
        notes.append("TR 族语料补扫：另有 %d 个 TR_*/_TR token 未定义且 exe 未命中（未列入分诊，"
                     "疑注释/误写）：%s" % (len(tr_unresolved),
                                        "、".join(x["symbol"] for x in tr_unresolved[:12])))
    if has_log and not classes and (used.get("parse_failed_slices") or 0) == 0:
        notes.append("该次编译解析失败切片 0：A 类无证据（若最终 BUILD FAILED，失败在后续 "
                     "打包/编码相位，属 C/B 类，不在 A 分诊范围）")
    reported = (used.get("failure_entries_reported") or 0) if has_log else 0
    if reported > len(used.get("entries") or []):
        notes.append("erbcc 日志只列前 %s 条（报告共 %s 条）：未列出部分无法归因，"
                     "分类只覆盖列出的样本" % (len(used.get("entries") or []), reported))
    if len(result["undefined_symbols"]) >= MAX_UNDEFINED_ENTRIES:
        notes.append("undefined_symbols 已截断到 %d 条（日志本身至多列 50 条失败条目）"
                     % MAX_UNDEFINED_ENTRIES)
    return result


def _format_triage(triage: dict) -> list:
    """人读：A 类分诊结论。"""
    lines = ["分类：%s（fixable=%s）"
             % (triage.get("classification"), triage.get("fixable"))]
    for b in triage.get("blockers") or []:
        lines.append("阻塞 [%s] %s：%s" % (b.get("class"), b.get("symbol"), b.get("evidence", "")))
    for a in triage.get("actions") or []:
        lines.append("可动作 [%s] %s：%s" % (a.get("class"), a.get("symbol"), a.get("next_step", "")))
    if triage.get("needs_compat_layer"):
        lines.append("needs_compat_layer：%s" % ", ".join(triage["needs_compat_layer"]))
    for note in triage.get("notes") or []:
        lines.append("注：%s" % note)
    return lines


# ------------------------------------------------------------------ 批量 A 类预检（--preflight）

def _read_games_tsv(path: str) -> list:
    """读 batch/games.tsv → [{列名: 值}]（只读，不写回）。"""
    rows = []
    with open(os.path.abspath(path), "r", encoding="utf-8", newline="") as fh:
        header = fh.readline().rstrip("\r\n").split("\t")
        for line in fh:
            line = line.rstrip("\r\n")
            if not line.strip():
                continue
            parts = line.split("\t")
            rows.append(dict(zip(header, parts)))
    return rows


def _own_root_ids(game_root: str, roots) -> list:
    """游戏根对应哪些语料根（eraMegaten 的 game_root 是 data/，用路径前缀匹配兜住）。"""
    game = os.path.normcase(os.path.abspath(game_root))
    out = []
    for rid, abs_root, _sub in roots:
        root = os.path.normcase(os.path.abspath(abs_root))
        if game == root or game.startswith(root + os.sep):
            out.append(rid)
    return out


def _write_json_file(path: str, payload: dict) -> None:
    """写 UTF-8 JSON（自动建父目录）。"""
    out_path = os.path.abspath(path)
    parent = os.path.dirname(out_path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(out_path, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(payload, fh, ensure_ascii=False, indent=2)
        fh.write("\n")


def _preflight_summary(games: list) -> dict:
    """汇总：按分类计数 / 可修清单 / 不可修清单 / needs_compat_layer。"""
    by_class = {}
    for game in games:
        cls = game.get("classification") or "?"
        by_class[cls] = by_class.get(cls, 0) + 1
    return {
        "by_classification": by_class,
        "fixable": [g["id"] for g in games if g.get("fixable")],
        "unfixable": [g["id"] for g in games if not g.get("fixable")],
        "needs_compat_layer": {g["id"]: g.get("needs_compat_layer") for g in games
                               if g.get("needs_compat_layer")},
    }


def _preflight_summary_md(payload: dict) -> str:
    """人读摘要（Markdown）：总表 + 逐款 blockers/actions/notes。"""
    games = payload.get("games") or []
    corpora = payload.get("corpora") or {}
    lines = ["# A 类预检分诊（EraPorter batch/scan_game.py --preflight）", ""]
    lines.append("- 生成时间：%s" % payload.get("generated_at"))
    lines.append("- 语料根 %d 个；定义索引：%s" % (len(corpora.get("roots") or []),
                                              corpora.get("definition_index")))
    lines.append("- 分类口径：A1 语料缺 ERB 层 / A2 原生扩展(exe 原生符号) / A3 档位能力(命令/保留名) / "
                 "A4 未知 fork 不兼容(无锚、原版同拒) / OK；"
                 "判定优先级 A4 > A2 > A1 > A3 > OK（A4 存在即净不可修）")
    lines.append("")
    lines.append("## 总表")
    lines.append("")
    lines.append("| id | classification | fixable | needs_compat_layer | blockers |")
    lines.append("|---|---|---|---|---|")
    for game in games:
        blockers = "；".join("%s[%s]" % (b.get("class"), b.get("symbol"))
                            for b in (game.get("blockers") or [])[:3]) or "-"
        lines.append("| %s | %s | %s | %s | %s |"
                     % (game.get("id"), game.get("classification"),
                        "yes" if game.get("fixable") else "no",
                        ", ".join(game.get("needs_compat_layer") or []) or "-", blockers))
    lines.append("")
    lines.append("## 逐款细节")
    for game in games:
        lines.append("")
        lines.append("### %s（%s）" % (game.get("id"), game.get("classification")))
        lines.append("")
        lines.append("- game_root：%s" % game.get("game_root"))
        lines.append("- fixable：%s" % ("yes" if game.get("fixable") else "no"))
        pe = game.get("pe_file_version") or {}
        if pe:
            lines.append("- PE FileVersion：%s"
                         % "；".join("%s=%s" % (k, v or "-") for k, v in pe.items()))
        diag = game.get("diagnostics") or {}
        if diag.get("engine_profile_suggested"):
            lines.append("- 建议引擎档：%s" % diag["engine_profile_suggested"])
        for blocker in game.get("blockers") or []:
            lines.append("- 阻塞 [%s] %s：%s"
                         % (blocker.get("class"), blocker.get("symbol"), blocker.get("evidence")))
        for action in game.get("actions") or []:
            lines.append("- 可动作 [%s] %s → %s"
                         % (action.get("class"), action.get("symbol"), action.get("next_step")))
        if game.get("needs_compat_layer"):
            lines.append("- needs_compat_layer：%s" % ", ".join(game["needs_compat_layer"]))
        for note in game.get("notes") or []:
            lines.append("- 注：%s" % note)
    return "\n".join(lines) + "\n"


def run_preflight(args) -> int:
    """对 batch/games.tsv 里的所有款做 A 类预检，产出 verify/a-preflight.json + 人读摘要。"""
    games_tsv = os.path.abspath(args.games)
    base = os.path.abspath(args.game_base)
    out_dir = os.path.abspath(args.out_dir) if args.out_dir else \
        os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "out")
    only = {x.strip() for x in (args.only or "").split(",") if x.strip()}
    rows = _read_games_tsv(games_tsv)
    # out/ 是并行 lane 的活工作区（会被重写/清空）：先把日志快照到稳定目录再解析，
    # 否则预检结果依赖扫描瞬间的文件状态，不可复现。
    snapshot_dir = os.path.abspath(args.log_snapshot_dir) if args.log_snapshot_dir else ""
    if snapshot_dir:
        os.makedirs(snapshot_dir, exist_ok=True)

    records = []
    for row in rows:
        game_id = (row.get("id") or "").strip()
        if not game_id or (only and game_id not in only):
            continue
        game_root = os.path.join(base, (row.get("game_root") or game_id).replace("/", os.sep))
        log_path = os.path.join(out_dir, game_id, "build.log")
        if os.path.isfile(log_path) and snapshot_dir:
            snap_path = os.path.join(snapshot_dir, game_id + ".build.log")
            try:
                with open(log_path, "rb") as src, open(snap_path, "wb") as dst:
                    dst.write(src.read())
                log_path = snap_path
            except OSError:
                pass
        if not os.path.isfile(log_path):
            log_path = ""
        print("[preflight] 扫描 %-14s %s" % (game_id, game_root), file=sys.stderr)
        scan = scan_game_root(game_root, log_path=log_path, probe_exes=True)
        records.append({"id": game_id, "row": row, "scan": scan})

    roots = discover_corpus_roots(base)
    for extra in (args.index_roots or []):
        extra_path = os.path.abspath(extra)
        if not os.path.isdir(extra_path):
            continue
        if os.path.isdir(os.path.join(extra_path, "ERB")):
            roots.append((os.path.basename(os.path.normpath(extra_path)), extra_path, "ERB"))
        else:
            roots.extend(discover_corpus_roots(extra_path))
    print("[preflight] 跨语料定义索引：%d 个语料根（缓存：%s）"
          % (len(roots), args.def_index_cache or "关"), file=sys.stderr)
    index, tr_usage, index_stats, from_cache = load_or_build_definition_index(
        roots, args.def_index_cache, args.refresh_index)
    print("[preflight] 定义索引：%s（缓存命中=%s）" % (index_stats, from_cache), file=sys.stderr)

    games = []
    for record in records:
        scan = record["scan"]
        probe = _probe_or_none(scan)
        triage = triage_compile_log(
            scan.get("compile_log"),
            game_id=record["id"],
            own_root_ids=_own_root_ids(scan.get("game_root") or "", roots),
            probe=probe, def_index=index, tr_usage=tr_usage, stock_symbols=_stock_symbols(probe))
        pe_versions = {}
        if probe:
            for exe in probe.get("exes", []):
                if "error" in exe or not exe.get("file_version"):
                    continue
                name = exe.get("name") or exe.get("label") or "exe"
                pe_versions.setdefault(name, exe.get("file_version"))
        tsv_status = record["row"].get("status") or ""
        if triage["classification"] == "A4" and tsv_status.upper().startswith("PASS"):
            triage["notes"].append(
                "games.tsv 状态=%s：既有批次靠降级/兼容档通过了，但严格档在 A4 构造上仍红；"
                "若继续走降级白名单需在清单登记（本预检不改 allowlist）" % tsv_status)
        games.append({
            "id": record["id"],
            "game_root": scan.get("game_root"),
            "classification": triage["classification"],
            "fixable": triage["fixable"],
            "blockers": triage["blockers"],
            "actions": triage["actions"],
            "notes": triage["notes"],
            "pe_file_version": pe_versions,
            "a4_evidence_correction": A4_EVIDENCE_CORRECTION,
            "undefined_symbols": triage["undefined_symbols"],
            "native_symbols": triage["native_symbols"],
            "needs_compat_layer": triage["needs_compat_layer"],
            "diagnostics": {
                "failure_classes": triage["failure_classes"],
                "compile_attempts": triage["attempts"],
                "engine_profile_suggested": (scan.get("engine") or {}).get("suggested"),
                "probe": _probe_summary(probe),
                "scan_summary": scan.get("summary"),
                "games_tsv_status": record["row"].get("status"),
            },
        })
        print("[preflight] %-14s → %-3s fixable=%-5s blockers=%d actions=%d compat=%s"
              % (record["id"], triage["classification"], triage["fixable"],
                 len(triage["blockers"]), len(triage["actions"]),
                 ",".join(triage["needs_compat_layer"]) or "-"), file=sys.stderr)

    payload = {
        "schema": SCHEMA_PREFLIGHT,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "generator": "batch/scan_game.py --preflight",
        "corpora": {"base": base, "roots": [[r[0], r[1], r[2]] for r in roots],
                    "definition_index": index_stats, "from_cache": from_cache},
        "games": games,
        "summary": _preflight_summary(games),
    }
    json_out = args.json_out or os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "out", "a-preflight.json")
    _write_json_file(json_out, payload)
    summary_out = args.summary_out or os.path.splitext(json_out)[0] + "-summary.md"
    with open(os.path.abspath(summary_out), "w", encoding="utf-8", newline="\n") as fh:
        fh.write(_preflight_summary_md(payload))
    print("[preflight] 写出 %s / %s" % (json_out, summary_out), file=sys.stderr)

    if args.json_only:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    elif not args.no_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    if args.summary_stdout:
        print(_preflight_summary_md(payload))
    return 0


# ------------------------------------------------------------------ CLI

def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    parser = argparse.ArgumentParser(
        description="只读扫描 era 游戏根：出包前体检 + A 类分诊（纯标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("game_root", nargs="?", default="",
                        help="游戏根目录（例 C:@@\\game@@\\eraAV）；--preflight 时可省略")
    parser.add_argument("--json-out", default="", metavar="PATH",
                        help="把 JSON 另存到文件（人读结论照常打印）")
    parser.add_argument("--json-only", action="store_true",
                        help="只把 JSON 打到 stdout，不打印人读结论")
    parser.add_argument("--no-json", action="store_true",
                        help="只打印人读结论，不把 JSON 打到 stdout")
    parser.add_argument("--strict", action="store_true",
                        help="有 fail 级体检时退出码 1（缺省恒 0，扫描本身不算失败）")
    # ---- A 类分诊（单款） ----
    parser.add_argument("--log", default="", metavar="PATH",
                        help="erbcc 编译日志 build.log（GBK/UTF-8 自适应）")
    parser.add_argument("--probe-exe", action="store_true",
                        help="顺带扫 exe 原生符号（batch/probe_exe.py）")
    parser.add_argument("--triage", action="store_true",
                        help="做 A 类分诊（隐含 --probe-exe；需同时给 --log）")
    parser.add_argument("--def-index-cache", default="", metavar="PATH",
                        help="跨语料定义索引缓存 JSON（省去重复全量扫描）")
    parser.add_argument("--refresh-index", action="store_true",
                        help="忽略缓存、重建定义索引")
    parser.add_argument("--index-root", action="append", default=[], dest="index_roots",
                        metavar="DIR", help="额外语料根（或语料父目录，可多次）")
    parser.add_argument("--no-cross-corpus", action="store_true",
                        help="单款分诊只索引自身语料（默认索引 game_root 同级所有语料）")
    parser.add_argument("--summary-stdout", action="store_true",
                        help="--preflight 时把人读摘要也打到 stdout")
    # ---- 批量预检 ----
    parser.add_argument("--preflight", action="store_true",
                        help="对 games.tsv 的 15 款批量做 A 类预检（写 a-preflight.json + 人读摘要）")
    parser.add_argument("--games", default=os.path.join(repo_root, "batch", "games.tsv"),
                        help="games.tsv 路径（--preflight）")
    parser.add_argument("--game-base", default="C:/game",
                        help="游戏语料根（--preflight，缺省 C:/game）")
    parser.add_argument("--out-dir", default="",
                        help="EraPorter out/ 目录（--preflight 从中找 out/<id>/build.log）")
    parser.add_argument("--only", default="",
                        help="--preflight 只跑这些 id（逗号分隔）")
    parser.add_argument("--summary-out", default="",
                        help="人读摘要输出路径（--preflight，缺省与 JSON 同目录同名 .md）")
    parser.add_argument("--log-snapshot-dir", default="",
                        help="--preflight 把 out/<id>/build.log 先快照到该目录再解析（out/ 会被并行"
                             "lane 重写；快照保证预检可复现）")
    args = parser.parse_args(argv)

    if args.preflight:
        return run_preflight(args)
    if not args.game_root:
        parser.error("需要 game_root（或用 --preflight 批量）")

    probe_needed = args.probe_exe or args.triage
    scan = scan_game_root(args.game_root, log_path=args.log, probe_exes=probe_needed)
    if args.triage:
        log_parse = scan.get("compile_log")
        if not isinstance(log_parse, dict) or log_parse.get("error"):
            scan["triage"] = {
                "classification": "OK", "fixable": True, "blockers": [], "actions": [],
                "undefined_symbols": [], "native_symbols": [], "needs_compat_layer": [],
                "notes": ["--triage 需要 --log（当前：%s）" % (args.log or "未给")],
                "failure_classes": {}, "attempts": [],
            }
        else:
            if args.no_cross_corpus:
                game_root = os.path.abspath(args.game_root)
                sub = "ERB" if os.path.isdir(os.path.join(game_root, "ERB")) else "data/ERB"
                roots = [(os.path.basename(os.path.normpath(game_root)), game_root, sub)]
            else:
                roots = discover_corpus_roots(os.path.dirname(os.path.abspath(args.game_root)))
            for extra in (args.index_roots or []):
                extra_path = os.path.abspath(extra)
                if os.path.isdir(os.path.join(extra_path, "ERB")):
                    roots.append((os.path.basename(os.path.normpath(extra_path)), extra_path, "ERB"))
                else:
                    roots.extend(discover_corpus_roots(extra_path))
            index, tr_usage, _stats, _cached = load_or_build_definition_index(
                roots, args.def_index_cache, args.refresh_index)
            probe = _probe_or_none(scan)
            scan["triage"] = triage_compile_log(
                log_parse, game_id=os.path.basename(os.path.normpath(args.game_root)),
                own_root_ids=_own_root_ids(args.game_root, roots), probe=probe,
                def_index=index, tr_usage=tr_usage, stock_symbols=_stock_symbols(probe))
    if args.json_out:
        _write_json_file(args.json_out, scan)
    report = format_report(scan)
    if args.json_only:
        print(json.dumps(scan, ensure_ascii=False, indent=2))
    else:
        print(report, file=sys.stderr)
        if not args.no_json:
            print(json.dumps(scan, ensure_ascii=False, indent=2))
    if args.strict and not (scan.get("summary") or {}).get("ok", False):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

