#!/usr/bin/env python3
"""扫描 out/*/ 生成 out/MANIFEST.tsv（批量出包的产物总清单）。

数据来源（按优先级）：

1. 每个游戏目录里的 build-result.json（batch/build_all.py 写的机器可读结果，最全）；
2. 没有结果文件时，从目录里的 *.apk 名称反解版本/包型/引擎（归档名由
   devtools/pack_release.py 的 archive_apk 生成），sha256 取同名 .apk.sha256.txt 或现算；
3. 游戏名/包名回落到 ports/<id>/profile.json 与 batch/games.tsv（git 里可查的记录）。

MANIFEST.tsv 的列（制表符分隔，一行一个游戏）::

    id  game_name  application_id  version  engine_profile  apk  bytes  sha256  timestamp  status

用法::

    python batch/manifest.py                 # 生成 out/MANIFEST.tsv 并打印摘要
    python batch/manifest.py --check         # 额外核对 sha256 / PASS 行是否都有 APK
    python batch/manifest.py --out-dir D:/x/out --quiet

纯 Python 标准库。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import time
from pathlib import Path

COLUMNS = ("id", "game_name", "application_id", "version", "engine_profile",
           "apk", "bytes", "sha256", "timestamp", "status")
HEADER = "\t".join(COLUMNS)

# 与 batch/build_all.py / devtools/pack_release.py 同一归档命名口径。
APK_NAME_RE = re.compile(
    r"^(?P<stem>.+)-(?P<vname>\d+(?:\.\d{0,2}))\+(?P<vcode>\d+)-"
    r"(?P<git>.+)-(?P<kind>full|noassets|skipassets|erbconly)-(?P<sha8>[0-9a-f]{8})\.apk$"
)
# (engine, version) -> profile id：三个档位的唯一出处是 Kotera/specs/engine-profiles.input.yaml。
PROFILE_OF = {
    ("v24", "1824+v24"): "v24_1824",
    ("em_ee", "1824+v22+EMv18+EEv57"): "em_ee_1824_v22",
    ("snake", "4.981"): "snake_4981",
}


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _read_json(path: Path) -> dict:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}
    return raw if isinstance(raw, dict) else {}


def load_games_rows(games_file: Path) -> dict:
    """games.tsv → {id: row}（只读；坏了就当空表，别让清单生成失败）。"""
    rows = {}
    try:
        lines = [ln for ln in games_file.read_text(encoding="utf-8").splitlines() if ln.strip()]
    except OSError:
        return rows
    if not lines:
        return rows
    header = lines[0].split("\t")
    for line in lines[1:]:
        parts = line.split("\t")
        if len(parts) != len(header):
            continue
        row = dict(zip(header, parts))
        if row.get("id"):
            rows[row["id"]] = row
    return rows


def _apk_info(apk: Path) -> dict:
    m = APK_NAME_RE.match(apk.name)
    return m.groupdict() if m else {}


def _sidecar_sha(apk: Path) -> str:
    for cand in (apk.with_name(apk.name + ".sha256.txt"),
                 apk.with_suffix(".sha256.txt")):
        if cand.is_file():
            try:
                text = cand.read_text(encoding="utf-8").strip()
            except OSError:
                continue
            token = text.split()[0].strip().lower() if text else ""
            if re.fullmatch(r"[0-9a-f]{64}", token or ""):
                return token
    return ""


def _fmt_time(epoch: float) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime(epoch))


def collect(out_dir: Path, games_file: Path, ports_dir: Path) -> tuple:
    """扫 out/*/ → (rows, problems)。rows 是按 id 排序的 dict 列表。"""
    rows = []
    problems = []
    games = load_games_rows(games_file)
    if not out_dir.is_dir():
        return rows, ["产物目录不存在：%s" % out_dir]
    for entry in sorted(out_dir.iterdir(), key=lambda p: p.name.lower()):
        if not entry.is_dir() or entry.name.startswith("."):
            continue
        game_id = entry.name
        result = _read_json(entry / "build-result.json")
        apks = sorted(entry.glob("*.apk"), key=lambda p: p.stat().st_mtime, reverse=True)
        apk = Path(result["apk"]) if result.get("apk") else (apks[0] if apks else None)
        if apk is not None and not apk.is_file():
            problems.append("%s：build-result.json 指向的 APK 不存在：%s" % (game_id, apk))
            apk = apks[0] if apks else None
        info = _apk_info(apk) if apk is not None else {}

        game_row = games.get(game_id, {})
        port_profile = _read_json(ports_dir / game_id / "profile.json")
        engine_cfg = _read_json(ports_dir / game_id / "engine.config.json")

        game_name = (result.get("game_name") or port_profile.get("gameName")
                     or game_row.get("app_label") or game_id)
        app_id = (result.get("application_id") or port_profile.get("applicationId")
                  or game_row.get("application_id") or "")

        version = result.get("version") or info.get("vname") or ""
        code = result.get("version_code") if result.get("version_code") is not None \
            else info.get("vcode")
        if code is not None:
            version = "%s+%s" % (version, code) if version else str(code)

        engine_profile = result.get("engine_profile") or ""
        if not engine_profile and engine_cfg:
            engine_profile = PROFILE_OF.get(
                (engine_cfg.get("engine"), engine_cfg.get("version")), "")

        sha = result.get("sha256") or ""
        if apk is not None:
            if not sha:
                sha = _sidecar_sha(apk)
            if not sha:
                sha = sha256_file(apk)
            bytes_ = apk.stat().st_size
            timestamp = result.get("finished_at") or _fmt_time(apk.stat().st_mtime)
            apk_rel = os.path.relpath(apk, out_dir.parent).replace(os.sep, "/")
        else:
            bytes_ = 0
            timestamp = result.get("finished_at") or ""
            apk_rel = ""

        status = result.get("status") or game_row.get("status") or "UNKNOWN"
        rows.append({
            "id": game_id,
            "game_name": game_name,
            "application_id": app_id,
            "version": version,
            "engine_profile": engine_profile,
            "apk": apk_rel,
            "bytes": str(bytes_),
            "sha256": sha,
            "timestamp": timestamp,
            "status": status,
        })
        # 清单级体检（只在 --check 时判红，生成清单本身不受影响）
        if status == "PASS" and apk is None:
            problems.append("%s：status=PASS 但没有 APK 产物" % game_id)
        if apk is not None and not sha:
            problems.append("%s：算不出 APK 的 sha256" % game_id)
    rows.sort(key=lambda row: row["id"])
    return rows, problems


def generate(out_dir: Path, games_file: Path | None = None,
             ports_dir: Path | None = None) -> Path:
    """生成 <out_dir>/MANIFEST.tsv，返回其路径。"""
    repo = repo_root()
    games_file = games_file or repo / "batch" / "games.tsv"
    ports_dir = ports_dir or repo / "ports"
    rows, _problems = collect(out_dir, games_file, ports_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / "MANIFEST.tsv"
    lines = [HEADER] + ["\t".join(row[col] for col in COLUMNS) for row in rows]
    tmp = out_dir / ("MANIFEST.tsv.tmp-%d" % os.getpid())
    tmp.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    os.replace(tmp, path)
    return path


def check(out_dir: Path, games_file: Path) -> int:
    """核对清单：sha256 与实物一致、PASS 行有 APK。返回 0/1。"""
    repo = repo_root()
    rows, problems = collect(out_dir, games_file, repo / "ports")
    for row in rows:
        if not row["apk"]:
            continue
        apk = out_dir.parent / row["apk"]
        if not apk.is_file():
            problems.append("%s：清单里的 APK 不存在：%s" % (row["id"], apk))
            continue
        if row["sha256"]:
            actual = sha256_file(apk)
            if actual != row["sha256"]:
                problems.append("%s：sha256 不符（清单 %s… / 实物 %s…）"
                                % (row["id"], row["sha256"][:16], actual[:16]))
        if int(row["bytes"] or 0) != apk.stat().st_size:
            problems.append("%s：字节数不符（清单 %s / 实物 %s）"
                            % (row["id"], row["bytes"], apk.stat().st_size))
    if problems:
        print("[manifest] 核对不通过：")
        for item in problems:
            print("  - %s" % item)
        return 1
    print("[manifest] 核对通过：%d 行（sha256 / 字节数 / PASS 产物齐全）" % len(rows))
    return 0


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        description="扫描 out/*/ 生成 out/MANIFEST.tsv（纯标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("--out-dir", default="", metavar="DIR",
                        help="产物根目录（缺省 <repo>/out）")
    parser.add_argument("--games-file", default="", metavar="PATH",
                        help="游戏清单（缺省 <repo>/batch/games.tsv）")
    parser.add_argument("--ports-dir", default="", metavar="DIR",
                        help="每游戏 profile 目录（缺省 <repo>/ports）")
    parser.add_argument("--check", action="store_true",
                        help="核对 sha256 / 字节数 / PASS 行的产物是否齐全（不通过退出 1）")
    parser.add_argument("--quiet", action="store_true", help="只写文件，不打印摘要")
    args = parser.parse_args(argv)

    repo = repo_root()
    out_dir = Path(args.out_dir).resolve() if args.out_dir else repo / "out"
    games_file = Path(args.games_file).resolve() if args.games_file else repo / "batch" / "games.tsv"
    ports_dir = Path(args.ports_dir).resolve() if args.ports_dir else repo / "ports"

    rows, problems = collect(out_dir, games_file, ports_dir)
    path = generate(out_dir, games_file, ports_dir)
    if not args.quiet:
        passed = sum(1 for row in rows if str(row.get("status", "")).startswith("PASS"))
        print("[manifest] 已写 %s（%d 行：PASS %d / 其它 %d）"
              % (path, len(rows), passed, len(rows) - passed))
    if args.check:
        return check(out_dir, games_file)
    for item in problems:
        print("[manifest] 提示：%s" % item, file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
