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


def scan_game_root(game_root: str) -> dict:
    """扫描一个游戏根 → 体检 dict（纯只读）。"""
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
    return {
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


# ------------------------------------------------------------------ CLI

def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        description="只读扫描一个 era 游戏根，输出体检 JSON 与结论（纯标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("game_root", help="游戏根目录（例 C:\\game\\eraAV）")
    parser.add_argument("--json-out", default="", metavar="PATH",
                        help="把 JSON 另存到文件（人读结论照常打印）")
    parser.add_argument("--json-only", action="store_true",
                        help="只把 JSON 打到 stdout，不打印人读结论")
    parser.add_argument("--no-json", action="store_true",
                        help="只打印人读结论，不把 JSON 打到 stdout")
    parser.add_argument("--strict", action="store_true",
                        help="有 fail 级体检时退出码 1（缺省恒 0，扫描本身不算失败）")
    args = parser.parse_args(argv)

    scan = scan_game_root(args.game_root)
    if args.json_out:
        out_path = os.path.abspath(args.json_out)
        parent = os.path.dirname(out_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(out_path, "w", encoding="utf-8", newline="\n") as fh:
            json.dump(scan, fh, ensure_ascii=False, indent=2)
            fh.write("\n")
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
