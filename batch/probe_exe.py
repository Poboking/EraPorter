#!/usr/bin/env python3
"""只读 exe 原生符号探针：ASCII + UTF-16LE 双编码扫 *.exe，提取 TR_*/自定义函数候选。

用途
----
批量出包时 erbcc 会报「未定义的标识符 'X'」；其中一类根因是**游戏自带定制引擎把 X 实现成
原生函数/命令**——这类符号在任何 ERB 语料里都没有定义，只扫语料永远找不到，必须去 exe 的
字符串资源里取证。本脚本只读、纯标准库地扫游戏根下的 *.exe 两个编码面：

- ASCII   ：rb"[\x20-\x7e]{N,}"（C 字符串 / 托管字符串堆里的 ASCII 段）
- UTF-16LE：rb"(?:(?:[\x20-\x7e]\x00){N,})"（.NET 程序集的元数据字符串堆；
  实测 Emuera-Anchor.exe 里的 TR_NAME 只在这里，ASCII 面不存在）

提取的「原生符号候选」分三族（函数名按 Emuera 惯例是大写 ASCII）：

- TR_*  前缀族（如 TR_NAME）——eraTW 系移植目标最常见的缺层符号；
- *_TR  后缀族（如 XXX_TR）；
- 全大写标识符族（如 STRJOIN/SPRITEWIDTH）——用于「exe 命中但可能只是基础引擎自带」的
  比对：调用方（batch/scan_game.py）拿它与 stock 引擎 exe 的符号集求差集，差集里的符号
  才是定制引擎新增的原生扩展。

本脚本只读：不写游戏目录、不跑 Gradle。输出 JSON 形状见 probe_game_root 的返回。

用法::

    python batch/probe_exe.py C:/game/eraAkumaMaid                 # 人读摘要(stderr)+JSON(stdout)
    python batch/probe_exe.py C:/game/eraAkumaMaid --json-out probe.json
    python batch/probe_exe.py C:/game/eraAkumaMaid --query TR_NAME # 只报某个符号的命中
    python batch/probe_exe.py C:/game/eraAkumaMaid --json-only     # 只吐 JSON（给脚本吃）
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time

SCHEMA_VERSION = 1

# 字符串最短长度：太短的串噪声大（单字母变量名/单字符常量），3 起步。
MIN_STRING_LEN = 3
# 候选 token 长度上限：太长的多半是 base64/哈希常量，不是符号。
MAX_TOKEN_LEN = 64

SKIP_DIRS = {".git", ".gradle", ".kotlin", "__pycache__"}

# 候选 token：字母/数字/下划线组成，且必须以字母或下划线开头（标识符形态）。
TOKEN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
TR_PREFIX_RE = re.compile(r"^TR_[A-Za-z0-9_]+$")
TR_SUFFIX_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*_TR$")
UPPER_RE = re.compile(r"^[A-Z][A-Z0-9_]*$")
# 版本串：只原样收集作证据。注意 .NET 单文件 bundle 的 assembly fileVersion（形如
# "fileVersion": "2.0.22.27201"）不是引擎版本，本脚本不做引擎族判定。
VERSION_RE = re.compile(r"\b\d+\.\d+(?:\.\d+){1,3}\b")
BUNDLE_VERSION_RE = re.compile(r'"fileVersion"\s*:\s*"([0-9][0-9.]*)"')

NON_TOKEN_SPLIT_RE = re.compile(r"[^A-Za-z0-9_]+")


# ------------------------------------------------------------------ exe 读取面

def read_bytes(path: str) -> bytes:
    """整读一个 exe（探针只读；exe 通常 < 30MB）。"""
    with open(path, "rb") as fh:
        return fh.read()


def ascii_strings(data: bytes, min_len: int = MIN_STRING_LEN):
    """ascii 面：连续可打印 ASCII 串 → [(offset, text)]。

    用字节正则而不是逐字节循环：20 个 exe 实测正则扫描是 IO 之后的主要成本，
    逐字节 Python 循环会慢一个数量级。
    """
    pat = rb"[\x20-\x7e]{%d,}" % min_len
    return [(m.start(), m.group().decode("ascii", "replace")) for m in re.finditer(pat, data)]


def utf16le_strings(data: bytes, min_len: int = MIN_STRING_LEN):
    """UTF-16LE 面：把可打印 ASCII 字符后跟 NUL 的串解出来（.NET 字符串堆布局）。

    只匹配 ASCII 范围的 UTF-16 串：Emuera 的函数/命令名都是 ASCII；日文串在这里不解，
    避免把代理对/非 BMP 噪声带进符号集。
    """
    pat = rb"(?:(?:[\x20-\x7e]\x00){%d,})" % min_len
    out = []
    for m in re.finditer(pat, data):
        try:
            out.append((m.start(), m.group().decode("utf-16-le")))
        except UnicodeDecodeError:  # pragma: no cover - 正则已限定 ASCII 范围
            continue
    return out


def _version_from_exe(path: str) -> str:
    """读 PE 的 FileVersion（仅 Windows；任何失败都返回空串，绝不抛）。

    与「引擎版本」不是一回事：.NET 单文件 bundle 的 FileVersion 是宿主程序集版本
    （常见 1.824.0.0），内部真正的引擎可能仍是 1.824 家族或私有改版。
    """
    if os.name != "nt":
        return ""
    try:
        import ctypes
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
        ms, ls = data[2], data[3]
        return "%d.%d.%d.%d" % (ms >> 16, ms & 0xFFFF, ls >> 16, ls & 0xFFFF)
    except Exception:
        return ""


# ------------------------------------------------------------------ 符号提取

def extract_tokens(runs) -> dict:
    """把字符串 run 切成标识符 token，按「首次出现」保留编码/偏移。

    runs: [(encoding, [(offset, text)...]), ...]；返回 {token: [{encoding, offset}...]}
    （同一 token 至多留 4 条命中证据，避免 JSON 爆炸）。
    """
    found = {}
    for encoding, strings in runs:
        for offset, text in strings:
            for tok in NON_TOKEN_SPLIT_RE.split(text):
                if not tok or len(tok) < 3 or len(tok) > MAX_TOKEN_LEN:
                    continue
                if not TOKEN_RE.match(tok):
                    continue
                bucket = found.get(tok)
                if bucket is None:
                    found[tok] = [{"encoding": encoding, "offset": offset}]
                elif len(bucket) < 4 and all(b["encoding"] != encoding for b in bucket):
                    bucket.append({"encoding": encoding, "offset": offset})
    return found


def probe_exe(path: str) -> dict:
    """探一个 exe → 原生符号候选 dict（纯只读）。"""
    data = read_bytes(path)
    ascii_runs = ascii_strings(data)
    utf16_runs = utf16le_strings(data)
    tokens = extract_tokens((("ascii", ascii_runs), ("utf-16-le", utf16_runs)))

    tr_prefix = sorted(t for t in tokens if TR_PREFIX_RE.match(t))
    tr_suffix = sorted(t for t in tokens if TR_SUFFIX_RE.match(t))
    upper = sorted(t for t in tokens if UPPER_RE.match(t))

    # 版本/打包证据：原样收集，供上层写分诊 note（不在此处判定引擎族）。
    versions = set()
    bundle_versions = set()
    for _off, text in ascii_runs + utf16_runs:
        for m in VERSION_RE.finditer(text):
            versions.add(m.group(0))
        for m in BUNDLE_VERSION_RE.finditer(text):
            bundle_versions.add(m.group(1))

    return {
        "name": os.path.basename(path),
        "path": os.path.abspath(path),
        "bytes": len(data),
        "file_version": _version_from_exe(path),
        "string_runs": {"ascii": len(ascii_runs), "utf-16-le": len(utf16_runs)},
        "token_count": len(tokens),
        "candidates": {
            "tr_prefix": tr_prefix,
            "tr_suffix": tr_suffix,
            "upper": upper,
        },
        "symbols": tokens,
        "evidence": {
            "versions": sorted(versions)[:40],
            "bundle_file_versions": sorted(bundle_versions)[:10],
        },
    }


def _find_exes(root: str, recursive: bool = True):
    """游戏根下所有 *.exe（默认递归；跳过 .git 等）。返回按名字排序的绝对路径。"""
    out = []
    if not os.path.isdir(root):
        return out
    stack = [os.path.abspath(root)]
    while stack:
        cur = stack.pop()
        try:
            with os.scandir(cur) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            if recursive and entry.name not in SKIP_DIRS:
                                stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False) and \
                                entry.name.lower().endswith(".exe"):
                            out.append(entry.path)
                    except OSError:
                        continue
        except OSError:
            continue
    return sorted(out, key=lambda p: p.lower())


def probe_game_root(root: str, recursive: bool = True) -> dict:
    """探一个游戏根下所有 exe → 聚合 JSON（纯只读）。

    返回::

        {
          "schema": 1,
          "scanned_at": "...",
          "root": "...",
          "encodings": ["ascii", "utf-16-le"],
          "exes": [<probe_exe 结果>...],
          "symbols": {token: [{"exe": 名字, "encoding": ..., "offset": ...}...]},
          "tr_family": {"tr_prefix": [...], "tr_suffix": [...]},
          "counts": {"exes": N, "tokens": N, "tr_family": N},
        }
    """
    started = time.time()
    exes = _find_exes(root, recursive=recursive)
    seen_labels = {}
    probes = []
    aggregated = {}
    for path in exes:
        try:
            probe = probe_exe(path)
        except OSError as exc:  # 读取失败不致命
            probes.append({"name": os.path.basename(path), "path": os.path.abspath(path),
                           "error": str(exc)})
            continue
        # 同名 exe（不同子目录）加序号区分，保证聚合证据可回溯。
        label = probe["name"]
        key = label.lower()
        if key in seen_labels:
            seen_labels[key] += 1
            label = "%s#%d" % (probe["name"], seen_labels[key])
        else:
            seen_labels[key] = 1
        probe["label"] = label
        probes.append(probe)
        for tok, hits in probe["symbols"].items():
            bucket = aggregated.setdefault(tok, [])
            for hit in hits:
                if len(bucket) >= 4:
                    break
                bucket.append({"exe": label, "encoding": hit["encoding"],
                               "offset": hit["offset"]})

    tr_prefix = sorted({t for p in probes for t in p.get("candidates", {}).get("tr_prefix", [])})
    tr_suffix = sorted({t for p in probes for t in p.get("candidates", {}).get("tr_suffix", [])})
    ok_exes = [p for p in probes if "error" not in p]
    return {
        "schema": SCHEMA_VERSION,
        "scanned_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "root": os.path.abspath(root),
        "encodings": ["ascii", "utf-16-le"],
        "exes": probes,
        "symbols": aggregated,
        "tr_family": {"tr_prefix": tr_prefix, "tr_suffix": tr_suffix},
        "counts": {
            "exes": len(ok_exes),
            "tokens": len(aggregated),
            "tr_family": len(tr_prefix) + len([s for s in tr_suffix if s not in tr_prefix]),
            "elapsed_ms": int((time.time() - started) * 1000),
        },
    }


def query_symbol(probed: dict, symbol: str) -> dict:
    """在聚合结果里查一个符号的命中证据（精确匹配；exe 符号按大写惯例）。"""
    hits = probed.get("symbols", {}).get(symbol)
    return {"symbol": symbol, "hits": hits or []}


def format_report(probed: dict, queries=None) -> str:
    """把探针结果渲染成人读摘要（纯文本）。"""
    lines = []
    lines.append("== exe 原生符号探针：%s ==" % os.path.basename(probed.get("root", "?")))
    counts = probed.get("counts") or {}
    lines.append("exe %d 个 / 标识符 %d 个 / TR 族 %d 个（编码面：ASCII + UTF-16LE；只读，%d ms）"
                 % (counts.get("exes", 0), counts.get("tokens", 0),
                    counts.get("tr_family", 0), counts.get("elapsed_ms", 0)))
    for probe in probed.get("exes", []):
        if "error" in probe:
            lines.append("  [ERR ] %s：%s" % (probe.get("name"), probe.get("error")))
            continue
        tr = probe.get("candidates", {}).get("tr_prefix", [])
        trs = probe.get("candidates", {}).get("tr_suffix", [])
        lines.append("  [OK  ] %s（%d tokens；FileVersion=%s；TR 前缀 %s / TR 后缀 %s）"
                     % (probe.get("label", probe.get("name")), probe.get("token_count", 0),
                        probe.get("file_version") or "-",
                        ",".join(tr) or "-", ",".join(trs) or "-"))
    fam = probed.get("tr_family") or {}
    if fam.get("tr_prefix") or fam.get("tr_suffix"):
        lines.append("TR 族符号：前缀 %s；后缀 %s"
                     % (", ".join(fam.get("tr_prefix", [])) or "-",
                        ", ".join(fam.get("tr_suffix", [])) or "-"))
    for q in queries or []:
        hits = probed.get("symbols", {}).get(q)
        if hits:
            lines.append("查询 %s：命中 %d 处 → %s"
                         % (q, len(hits), "；".join(
                             "%s(%s@%d)" % (h["exe"], h["encoding"], h["offset"]) for h in hits)))
        else:
            lines.append("查询 %s：exe 里未命中（不是 exe 原生符号）" % q)
    lines.append("（只读探针；.NET 单文件 bundle 的 fileVersion 不是引擎版本，勿当引擎族证据）")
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
        description="只读 exe 原生符号探针（ASCII + UTF-16LE），提取 TR_*/自定义函数候选",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("path", help="游戏根目录或单个 exe")
    parser.add_argument("--json-out", default="", metavar="PATH", help="JSON 另存到文件")
    parser.add_argument("--json-only", action="store_true", help="只把 JSON 打到 stdout")
    parser.add_argument("--no-json", action="store_true", help="只打印人读摘要，不吐 JSON")
    parser.add_argument("--no-recursive", action="store_true", help="只扫根目录一层 *.exe")
    parser.add_argument("--query", action="append", default=[], metavar="SYMBOL",
                        help="额外查询某符号是否命中（可多次）")
    parser.add_argument("--no-symbols", action="store_true",
                        help="JSON 不输出全量 symbols 映射（只留 candidates 三族）")
    args = parser.parse_args(argv)

    path = os.path.abspath(args.path)
    if os.path.isfile(path) and path.lower().endswith(".exe"):
        probe = probe_exe(path)
        probe["label"] = probe["name"]
        probed = {
            "schema": SCHEMA_VERSION,
            "scanned_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "root": os.path.dirname(path),
            "encodings": ["ascii", "utf-16-le"],
            "exes": [probe],
            "symbols": {t: [{"exe": probe["name"], **h}] for t, hits in probe["symbols"].items()
                        for h in hits[:1]},
            "tr_family": {
                "tr_prefix": probe["candidates"]["tr_prefix"],
                "tr_suffix": probe["candidates"]["tr_suffix"],
            },
            "counts": {"exes": 1, "tokens": probe["token_count"],
                       "tr_family": len(probe["candidates"]["tr_prefix"])
                       + len(probe["candidates"]["tr_suffix"]),
                       "elapsed_ms": 0},
        }
    else:
        probed = probe_game_root(path, recursive=not args.no_recursive)

    payload = dict(probed)
    if args.no_symbols:
        payload.pop("symbols", None)

    if args.json_out:
        out_path = os.path.abspath(args.json_out)
        parent = os.path.dirname(out_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(out_path, "w", encoding="utf-8", newline="\n") as fh:
            json.dump(payload, fh, ensure_ascii=False, indent=2)
            fh.write("\n")

    report = format_report(probed, args.query)
    if args.json_only:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        print(report, file=sys.stderr)
        if not args.no_json:
            print(json.dumps(payload, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
