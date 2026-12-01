#!/usr/bin/env python3
"""扫描 out/*/ 生成 out/MANIFEST.tsv（批量出包的产物总清单）。

数据来源（按优先级）：

1. 每个游戏目录里的 build-result.json（batch/build_all.py 写的机器可读结果，最全）；
2. 没有结果文件的旧包：version 从归档名回填 —— devtools/pack_release.py 的
   archive_apk 口径是 <stem>-<vname>+<vcode>-<git>-<kind>-<sha8>.apk；
   归档残留的 *.apk.sha256.txt 侧车同样是归档名（优先取 sha8 与实物 sha256
   前缀一致且 mtime 最新的一条 —— APK 本体被去掉 -git-kind- 后处理改名时，
   靠侧车仍能还原真实版本，如 eratohoReverse 1.0.5+6）；再退一步从 *.apk
   主干名里取 -<vname>+<vcode>-。
   engine_profile 从 batch/games.tsv 该行 notes 里的归档记录
   「出包 <ver> / <profile> /」回填，其次 ports/<id>/engine.config.json；
3. 游戏名/包名回落到 ports/<id>/profile.json 与 batch/games.tsv（git 里可查的记录）。

清单只纳入 batch/games.tsv 里登记的游戏 id：out/e2e、out/erbc、out/erbc_rescue
这类非游戏目录（以及任何未登记目录）不会产生 UNKNOWN 行。有 APK 的行如果
version / engine_profile 回填不出来，直接报错退出（不再静默写空串）。

MANIFEST.tsv 的列（制表符分隔，一行一个游戏）::

    id  game_name  application_id  version  engine_profile  apk  bytes  sha256  timestamp  status

用法::

    python batch/manifest.py                 # 生成 out/MANIFEST.tsv 并打印摘要
    python batch/manifest.py --check         # 另做自检：sha256/字节数与实物一致、PASS 行必须有 APK（红则退出 1）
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
APK_ARCHIVE_RE = re.compile(
    r"^(?P<stem>.+?)-(?P<vname>\d+(?:\.\d{1,3})*)\+(?P<vcode>\d+)-"
    r"(?P<git>.+)-(?P<kind>full|noassets|skipassets|erbconly)-(?P<sha8>[0-9a-f]{8})\.apk$"
)
# APK 本体可能被后处理改名（去掉 -git-kind-），退而取主干里的 <vname>+<vcode>。
APK_VERSION_RE = re.compile(r"-(?P<vname>\d+(?:\.\d{1,3})*)\+(?P<vcode>\d+)-")
# (engine, version) -> profile id：三个档位的唯一出处是 Kotera/specs/engine-profiles.input.yaml。
PROFILE_OF = {
    ("v24", "1824+v24"): "v24_1824",
    ("em_ee", "1824+v22+EMv18+EEv57"): "em_ee_1824_v22",
    ("snake", "4.981"): "snake_4981",
}
PROFILE_IDS = tuple(sorted(set(PROFILE_OF.values())))
# games.tsv notes 里 build_all 写的归档记录：「… 出包 1.0.0+1 / snake_4981 / 52MiB …」。
NOTE_ENGINE_RE = re.compile(
    r"出包\s+\S+\s*/\s*(?P<profile>%s)\s*/" % "|".join(map(re.escape, PROFILE_IDS))
)


class ManifestError(RuntimeError):
    """清单无法可靠生成（games.tsv 读不到 / 旧包回填不出 version、engine 等）。"""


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
    """games.tsv -> {id: row}（只读；坏了就当空表，由调用方判错）。"""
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


def _archive_version(apk: Path, sha: str) -> str:
    """从归档名反解 <vname>+<vcode>；APK 本体与其 .apk.sha256.txt 侧车都算。"""
    suffix = ".sha256.txt"
    candidates = [(apk.name, apk.stat().st_mtime)]
    try:
        for sidecar in apk.parent.glob("*" + suffix):
            candidates.append((sidecar.name[: -len(suffix)], sidecar.stat().st_mtime))
    except OSError:
        pass
    best = None
    for name, mtime in candidates:
        match = APK_ARCHIVE_RE.match(name)
        if match is None:
            continue
        # 归档名里的 sha8 必须就是这枚 APK 的 sha256 前缀，避免把旧归档的版本安到新包上。
        if sha and match.group("sha8") != sha[:8]:
            continue
        if best is None or (mtime, name) > best[0]:
            best = ((mtime, name), match)
    if best is not None:
        return "%s+%s" % (best[1].group("vname"), best[1].group("vcode"))
    match = APK_VERSION_RE.search(apk.name)
    if match is not None:
        return "%s+%s" % (match.group("vname"), match.group("vcode"))
    return ""


def _engine_from_notes(notes: str) -> str:
    """从 games.tsv 的 notes 里取归档记录中的引擎档；记录缺锚时只认唯一出现的档名。"""
    if not notes:
        return ""
    match = NOTE_ENGINE_RE.search(notes)
    if match is not None:
        return match.group("profile")
    hits = [profile for profile in PROFILE_IDS if profile in notes]
    return hits[0] if len(hits) == 1 else ""


def _engine_from_config(config: dict) -> str:
    return PROFILE_OF.get((config.get("engine"), config.get("version")), "")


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
    """扫 out/<id>/ -> (rows, problems, skipped)。

    rows 按 id 排序；problems 是清单级提示（--check 一并判红，生成本身不受影响）；
    skipped 是被过滤掉、未在 games.tsv 登记的非游戏目录名。有 APK 却回填不出
    version / engine_profile 的行直接抛 ManifestError（不静默写空串）。
    """
    games = load_games_rows(games_file)
    if not games:
        raise ManifestError("游戏清单为空或读不到：%s（清单只纳入登记过的 id）" % games_file)
    if not out_dir.is_dir():
        raise ManifestError("产物目录不存在：%s" % out_dir)

    rows = []
    problems = []
    skipped = []
    fatal = []
    for entry in sorted(out_dir.iterdir(), key=lambda p: p.name.lower()):
        if not entry.is_dir() or entry.name.startswith("."):
            continue
        game_id = entry.name
        game_row = games.get(game_id)
        if game_row is None:
            skipped.append(game_id)
            continue

        result = _read_json(entry / "build-result.json")
        apks = sorted(entry.glob("*.apk"), key=lambda p: p.stat().st_mtime, reverse=True)
        apk = Path(result["apk"]) if result.get("apk") else (apks[0] if apks else None)
        if apk is not None and not apk.is_file():
            problems.append("%s：build-result.json 指向的 APK 不存在：%s" % (game_id, apk))
            apk = apks[0] if apks else None

        port_profile = _read_json(ports_dir / game_id / "profile.json")
        port_engine = _read_json(ports_dir / game_id / "engine.config.json")

        game_name = (result.get("game_name") or port_profile.get("gameName")
                     or game_row.get("app_label") or game_id)
        app_id = (result.get("application_id") or port_profile.get("applicationId")
                  or game_row.get("application_id") or "")

        sha = str(result.get("sha256") or "")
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

        if result.get("version"):
            version = str(result["version"])
            if result.get("version_code") is not None:
                version = "%s+%s" % (version, result["version_code"])
        elif apk is not None:
            version = _archive_version(apk, sha)
        else:
            version = ""

        engine_profile = str(result.get("engine_profile") or "")
        if not engine_profile:
            engine_profile = _engine_from_notes(str(game_row.get("notes") or ""))
        if not engine_profile:
            engine_profile = _engine_from_config(port_engine)

        if apk is not None:
            gaps = [name for name, value in (("version", version),
                                             ("engine_profile", engine_profile)) if not value]
            if gaps:
                fatal.append("%s：有 APK 但回填不出 %s（旧包缺 build-result.json；"
                             "需要归档名/APK 名可解析、games.tsv 记录或 ports 档位可读）"
                             % (game_id, " / ".join(gaps)))
        if apk is not None and not sha:
            problems.append("%s：算不出 APK 的 sha256" % game_id)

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
            "status": result.get("status") or game_row.get("status") or "UNKNOWN",
        })
    if fatal:
        raise ManifestError("旧包回填失败：\n  - " + "\n  - ".join(fatal))
    rows.sort(key=lambda row: row["id"])
    return rows, problems, skipped


def _write_manifest(out_dir: Path, rows: list) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / "MANIFEST.tsv"
    lines = [HEADER] + ["\t".join(row[col] for col in COLUMNS) for row in rows]
    tmp = out_dir / ("MANIFEST.tsv.tmp-%d" % os.getpid())
    tmp.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    os.replace(tmp, path)
    return path


def generate(out_dir: Path, games_file: Path | None = None,
             ports_dir: Path | None = None) -> Path:
    """生成 <out_dir>/MANIFEST.tsv，返回其路径；无法可靠生成时抛 ManifestError。"""
    repo = repo_root()
    games_file = games_file or repo / "batch" / "games.tsv"
    ports_dir = ports_dir or repo / "ports"
    rows, _problems, _skipped = collect(out_dir, games_file, ports_dir)
    return _write_manifest(out_dir, rows)


def check(rows: list, problems: list, out_dir: Path) -> int:
    """自检：sha256 / 字节数与实物一致、PASS 行必须有 APK。返回 0/1。"""
    issues = list(problems)
    for row in rows:
        game_id = row["id"]
        if str(row.get("status") or "").startswith("PASS") and not row["apk"]:
            issues.append("%s：status=%s 但没有 APK 产物" % (game_id, row["status"]))
            continue
        if not row["apk"]:
            continue
        apk = out_dir.parent / row["apk"]
        if not apk.is_file():
            issues.append("%s：清单里的 APK 不存在：%s" % (game_id, apk))
            continue
        actual_bytes = apk.stat().st_size
        try:
            listed_bytes = int(row["bytes"] or 0)
        except ValueError:
            listed_bytes = -1
        if listed_bytes != actual_bytes:
            issues.append("%s：字节数不符（清单 %s / 实物 %d）"
                          % (game_id, row["bytes"], actual_bytes))
        if row["sha256"]:
            actual = sha256_file(apk)
            if actual != row["sha256"]:
                issues.append("%s：sha256 不符（清单 %s… / 实物 %s…）"
                              % (game_id, row["sha256"][:16], actual[:16]))
        else:
            issues.append("%s：清单里没有 sha256" % game_id)
    if issues:
        print("[manifest] 核对不通过：")
        for item in issues:
            print("  - %s" % item)
        return 1
    print("[manifest] 核对通过：%d 行（sha256 / 字节数 / PASS 行 APK 齐全）" % len(rows))
    return 0


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        description="扫描 out/*/ 生成 out/MANIFEST.tsv（纯标准库；只纳入 games.tsv 登记的游戏）",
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
                        help="自检 sha256 / 字节数 / PASS 行产物是否齐全（不通过退出 1）")
    parser.add_argument("--quiet", action="store_true", help="只写文件，不打印摘要")
    args = parser.parse_args(argv)

    repo = repo_root()
    out_dir = Path(args.out_dir).resolve() if args.out_dir else repo / "out"
    games_file = Path(args.games_file).resolve() if args.games_file else repo / "batch" / "games.tsv"
    ports_dir = Path(args.ports_dir).resolve() if args.ports_dir else repo / "ports"

    try:
        rows, problems, skipped = collect(out_dir, games_file, ports_dir)
        path = _write_manifest(out_dir, rows)
    except ManifestError as exc:
        print("[manifest] 错误：%s" % exc, file=sys.stderr)
        return 2

    if not args.quiet:
        passed = sum(1 for row in rows if str(row.get("status", "")).startswith("PASS"))
        print("[manifest] 已写 %s（%d 行：PASS %d / 其它 %d）"
              % (path, len(rows), passed, len(rows) - passed))
        if skipped:
            print("[manifest] 跳过非游戏目录：%s" % "、".join(skipped), file=sys.stderr)
        for item in problems:
            print("[manifest] 提示：%s" % item, file=sys.stderr)
    if args.check:
        return check(rows, problems, out_dir)
    return 0


if __name__ == "__main__":
    sys.exit(main())
