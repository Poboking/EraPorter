#!/usr/bin/env python3
"""统一兼容回归闸：对 ports/<id> 跑「校验 → dry-run 命令形状 → 可选出包 → 可选冒烟」矩阵。

B3 架构契约（compat-series/research/COMPAT-ARCH-CONTRACT.md §3/§4）要求所有 port 走同一条
build_all 流水线，游戏差异只允许落在 ports/<id>/ 下的数据里。本工具把这条口径变成可重复执行的
回归闸：一次调用产出机器可读 JSON + 人读 MD，逐 port 逐阶段给 PASS / FAIL / TODO / SKIP。

阶段（固定顺序）::

    validate   调 lane-21 的 devtools/validate_port.py（契约 §2 六条不变量）；
               接口未就绪时记 TODO，不阻塞其余阶段。
    dry_run    调 batch/build_all.py --dry-run --only <id>，校验 staging / 补层 / 引擎档 /
               编译与出包命令构造（不编译、不写盘、不占 build slot）。
    compile    可选（--compile，必须 --ids 且恰好一款）：抢共享 build slot 后真出包，
               读 out/<id>/build-result.json 判 PASS/FAIL；结束必释放 slot（finally）。
    smoke      可选（--smoke）：调 lane-24 的 devtools/verify_apk_smoke.py（契约 §4），
               接口未就绪记 TODO；APK 取本次 compile 产物，否则取 out/<id>/ 既有产物。

用法::

    python devtools/compat_regression.py                 # 全量：validate + dry-run
    python devtools/compat_regression.py --ids akumamaid # 只跑一款
    python devtools/compat_regression.py --ids eraav --compile --smoke
    python devtools/compat_regression.py --strict        # TODO 也判失败（CI 用）

报告缺省写 out/compat-regression/report.{json,md}（out/ 已在 .gitignore，不入库）。
退出码：0 = 无 FAIL；1 = 有 FAIL（--strict 时 TODO 也算）；2 = 参数/环境不满足。

本工具只用 Python 标准库；出包本体由子进程拉起，不改 batch/build_all.py 与 ports/ 数据。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

SCHEMA_VERSION = 1
TOOL_NAME = "compat_regression"

# 仓内相对路径（唯一出处；与 batch/build_all.py、契约 §2/§4 对齐）
GAMES_FILE_REL = "batch/games.tsv"
BUILD_ALL_REL = "batch/build_all.py"
# lane-21 把 validate_port.py 落在 batch/（devtools/ 是契约早期写法，保留兼容探测）
VALIDATE_PORT_CANDIDATES = ("batch/validate_port.py", "devtools/validate_port.py")
VALIDATE_PORT_REL = VALIDATE_PORT_CANDIDATES[0]
VERIFY_SMOKE_REL = "devtools/verify_apk_smoke.py"
OUT_ROOT_REL = "out"
REPORT_DIR_REL = "out/compat-regression"

# 契约 §4 固定接口：verify_apk_smoke.py --apk <path> --json-out <path>，exit 0 = pass。
SMOKE_JSON_KEYS = ("schema", "id", "apk", "sha256", "load_ok", "config_ok", "probe_ok",
                   "errors", "duration_ms")

# 共享 build slot 脚本（PLAN §2 纪律：任何 gradle 调用前 acquire，结束 release）。
DEFAULT_SLOT_SCRIPT = r"C:/DSH/compat-series/tools/build_slot.py"
DEFAULT_SLOT_NAME = "compat-regression"

# 阶段状态词表
PASS = "PASS"
FAIL = "FAIL"
TODO = "TODO"          # 契约接口未就绪（lane-21/22/24 尚未接线）
SKIP = "SKIP"          # 本阶段未请求
NOT_RUN = "NOT_RUN"    # 前序阶段失败导致未执行

STAGES = ("validate", "dry_run", "compile", "smoke")


class UsageError(RuntimeError):
    """参数或环境不满足，直接 exit 2，不进逐端口循环。"""


# ------------------------------------------------------------------ 基础工具

def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def now_iso() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S%z")


def _python() -> str:
    return sys.executable or "python"


def _tail(text: str, lines: int = 12) -> str:
    rows = [ln.rstrip() for ln in str(text or "").splitlines() if ln.strip()]
    return "\n".join(rows[-lines:])


def _sha256(path: Path) -> str:
    import hashlib
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _read_json(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None


def _run(cmd, cwd: Path, timeout: int, env=None, log_path: Path | None = None,
         quiet: bool = False) -> dict:
    """跑子进程；返回 {rc, out, duration_ms, timeout}。stdout/stderr 合并。"""
    started = time.time()
    merged = dict(os.environ)
    merged.setdefault("PYTHONUTF8", "1")
    merged.setdefault("PYTHONIOENCODING", "utf-8")
    merged.pop("HTTP_PROXY", None)
    merged.pop("HTTPS_PROXY", None)
    if env:
        merged.update(env)
    run_cmd = [str(x) for x in cmd]
    if not quiet:
        print("    $ " + subprocess.list2cmdline(run_cmd), flush=True)
    try:
        proc = subprocess.run(run_cmd, cwd=str(cwd), env=merged, timeout=max(1, int(timeout)),
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        out = proc.stdout.decode("utf-8", "replace") if proc.stdout else ""
        rc = proc.returncode
        timed_out = False
    except subprocess.TimeoutExpired as exc:
        out = (exc.stdout or b"").decode("utf-8", "replace") if exc.stdout else ""
        out += "\n[TIMEOUT] 超过 %ss\n" % timeout
        rc = 124
        timed_out = True
    duration = int((time.time() - started) * 1000)
    if log_path is not None:
        try:
            log_path.parent.mkdir(parents=True, exist_ok=True)
            log_path.write_text(out, encoding="utf-8", newline="\n")
        except OSError:
            pass
    return {"rc": rc, "out": out, "duration_ms": duration, "timeout": timed_out}


def _git(repo: Path, *args: str) -> str:
    try:
        proc = subprocess.run(["git", "-C", str(repo), *args], stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=30)
        return proc.stdout.decode("utf-8", "replace").strip()
    except (OSError, subprocess.TimeoutExpired):
        return ""


# ------------------------------------------------------------------ 端口清单

def read_games(repo: Path, games_file: Path | None = None) -> list:
    """读 batch/games.tsv 的 id 与 engine_try 列（不依赖 build_all 的模块）。"""
    path = games_file or (repo / GAMES_FILE_REL)
    if not path.is_file():
        raise UsageError("找不到游戏清单：%s" % path)
    lines = path.read_text(encoding="utf-8").splitlines()
    if not lines:
        raise UsageError("游戏清单为空：%s" % path)
    header = lines[0].split("\t")
    rows = []
    for line in lines[1:]:
        if not line.strip():
            continue
        parts = line.split("\t")
        while len(parts) < len(header):
            parts.append("")
        row = dict(zip(header, parts))
        if not row.get("id", "").strip():
            continue
        rows.append({
            "id": row["id"].strip(),
            "engine_try": [p.strip() for p in row.get("engine_try", "").split(",") if p.strip()],
            "game_root": row.get("game_root", "").strip(),
            "status": row.get("status", "").strip(),
        })
    return rows


def select_rows(rows: list, ids_arg: str) -> list:
    if not ids_arg.strip():
        return list(rows)
    wanted = [item.strip() for item in ids_arg.split(",") if item.strip()]
    by_id = {row["id"]: row for row in rows}
    unknown = [item for item in wanted if item not in by_id]
    if unknown:
        raise UsageError("--ids 里有未知端口：%s（清单里有：%s）"
                         % (unknown, sorted(by_id)))
    if len(wanted) != len(set(wanted)):
        raise UsageError("--ids 里有重复端口：%s" % wanted)
    return [by_id[item] for item in wanted]


def _port_dir(repo: Path, port_id: str) -> Path:
    return repo / "ports" / port_id


def _declared_compat(repo: Path, port_id: str) -> dict:
    """解析 ports/<id>/compat.yaml 的补层声明（契约 §2；不依赖 PyYAML）。

    返回 {"declared": bool, "erb": int, "patches": int, "allowlist": str, "engine_profile": str}。
    compat.yaml 是契约目标态的唯一兼容声明；build_all 尚未消费它时 dry-run 校验会判 FAIL
    （原因里点名 lane-22 接线 TODO），消费后自动转 PASS。
    """
    path = _port_dir(repo, port_id) / "compat.yaml"
    info = {"declared": False, "erb": 0, "patches": 0, "allowlist": "",
            "engine_profile": "", "engine_try": [], "erb_names": [], "patch_names": []}
    if not path.is_file():
        return info
    info["declared"] = True
    erb_names = []
    patch_names = []
    allowlist_file = ""
    engine_profile = ""
    engine_try = []
    section = ""
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.split("#", 1)[0].rstrip()
        if not line.strip():
            continue
        stripped = line.strip()
        if not raw.startswith((" ", "\t")):
            section = stripped.split(":", 1)[0]
            continue
        key = stripped.split(":", 1)[0]
        if section == "engine" and key == "profile":
            engine_profile = stripped.split(":", 1)[1].strip()
        elif section == "engine" and key == "try":
            value = stripped.split(":", 1)[1].strip()
            if value.startswith("[") and value.endswith("]"):
                engine_try = [x.strip().strip("'\"") for x in value[1:-1].split(",")
                              if x.strip()]
        elif section == "compat" and key == "erb":
            value = stripped.split(":", 1)[1].strip()
            if value.startswith("[") and value.endswith("]"):
                erb_names = [x.strip().strip("'\"") for x in value[1:-1].split(",")
                             if x.strip()]
        elif section == "compat" and stripped.startswith("- path:"):
            patch_names.append(stripped.split(":", 1)[1].strip().strip("'\""))
        elif section == "allowlist" and key == "file":
            allowlist_file = stripped.split(":", 1)[1].strip().strip("'\"")
    info.update({"erb": len(erb_names), "patches": len(patch_names),
                 "allowlist": allowlist_file, "engine_profile": engine_profile,
                 "engine_try": engine_try, "erb_names": erb_names,
                 "patch_names": patch_names})
    return info


# ------------------------------------------------------------------ 阶段：validate（lane-21 接口）

def _validate_cli(script: Path) -> list:
    """探测 validate_port.py 的 CLI：优先 --port / --id / --ids / --only，否则退回位置参数。"""
    probe = _run([_python(), str(script), "--help"], cwd=script.parent.parent,
                 timeout=60, quiet=True)
    help_text = probe["out"]
    flags = set(re.findall(r"--[A-Za-z][A-Za-z0-9_-]*", help_text))
    for flag in ("--port", "--id", "--ids", "--only"):
        if flag in flags:
            return [flag]
    return []  # 位置参数


def _supports_flag(script: Path, flag: str) -> bool:
    probe = _run([_python(), str(script), "--help"], cwd=script.parent.parent,
                 timeout=60, quiet=True)
    return flag in probe["out"]


def _find_validate_script(repo: Path, override: str) -> Path | None:
    if override:
        path = Path(override)
        return path if path.is_file() else None
    for rel in VALIDATE_PORT_CANDIDATES:
        path = repo / rel
        if path.is_file():
            return path
    return None


def _validate_port_payload(payload, port_id: str) -> dict:
    """从 validate_port.py 的 JSON 里取本 port 的状态与逐条不变量（schema 宽松解析）。"""
    if not isinstance(payload, dict):
        return {}
    for item in payload.get("ports") or []:
        if isinstance(item, dict) and item.get("id") == port_id:
            return item
    return {}


def stage_validate(repo: Path, port_id: str, ctx: dict, report_dir: Path) -> dict:
    script = _find_validate_script(repo, ctx.get("validate_script") or "")
    if script is None:
        return {
            "status": TODO,
            "reason": "lane-21 接口未就绪：%s 不存在（契约 §2 六条不变量校验）"
                      % " 或 ".join(VALIDATE_PORT_CANDIDATES),
            "duration_ms": 0,
        }
    if "validate_cli" not in ctx:
        ctx["validate_cli"] = _validate_cli(script)
        ctx["validate_json_flag"] = _supports_flag(script, "--json-out")
        ctx["validate_strict_flag"] = _supports_flag(script, "--strict")
    json_out = report_dir / ("validate-%s.json" % port_id)
    cmd = [_python(), str(script), *ctx["validate_cli"], port_id]
    if ctx.get("validate_json_flag"):
        cmd += ["--json-out", str(json_out)]
    if ctx.get("strict") and ctx.get("validate_strict_flag"):
        cmd += ["--strict"]  # 收口最终闸：校验器的 WARN 一并升 FAIL
    run = _run(cmd, cwd=repo, timeout=ctx["validate_timeout"])
    evidence = {"command": subprocess.list2cmdline(cmd), "exit": run["rc"]}
    port_payload = {}
    if json_out.is_file():
        payload = _read_json(json_out)
        port_payload = _validate_port_payload(payload, port_id)
        if port_payload:
            evidence["checks"] = [
                {k: item.get(k) for k in ("check", "status", "detail")}
                for item in (port_payload.get("checks") or []) if isinstance(item, dict)
            ]
            evidence["summary"] = port_payload.get("status")
            evidence["digests_recorded"] = (port_payload.get("digests") or {}).get("recorded")
    warnings = []
    if isinstance(port_payload, dict) and port_payload.get("status") == "WARN" and run["rc"] == 0:
        for item in port_payload.get("checks") or []:
            if isinstance(item, dict) and item.get("status") == "WARN":
                warnings.append("%s：%s" % (item.get("check"), item.get("detail")))
    status = PASS
    reason = ""
    if run["rc"] != 0:
        status = FAIL
        failed = [item for item in (port_payload.get("checks") or [])
                  if isinstance(item, dict) and item.get("status") == "FAIL"]
        detail = "；".join("%s(%s)" % (item.get("check"), item.get("detail"))
                           for item in failed[:4]) if failed else _tail(run["out"]) or "(无输出)"
        reason = "validate_port 退出码 %s：%s" % (run["rc"], detail)
    result = {
        "status": status,
        "reason": reason,
        "duration_ms": run["duration_ms"],
        "evidence": evidence,
    }
    if warnings:
        result["warnings"] = warnings
    return result


# ------------------------------------------------------------------ 阶段：dry-run（build_all 命令形状）

_PROFILE_LINE_RE = re.compile(r"档位\s+\d+/\d+：([A-Za-z0-9_]+)")


def analyze_dry_run(output: str, port_id: str, engine_try: list,
                     declared: dict, build_all_wired: bool) -> list:
    """对 build_all --dry-run 的输出做结构校验，返回 [{name, ok, detail, severity}]。

    severity：`fail` = 真回归；`todo` = 契约接口尚未接线（过渡态，不判红）。
    detail 只在检查失败时保留，供 MD/JSON 直接给出「哪条构造不满足」。
    """
    checks = []

    def add(name: str, ok: bool, detail: str = "", severity: str = "fail") -> None:
        checks.append({"name": name, "ok": bool(ok),
                       "detail": "" if ok else detail, "severity": severity})

    if ("[%s]" % port_id) not in output:
        add("port_section", False, "输出里没有 [%s] 段" % port_id)
        return checks
    add("port_section", True)

    add("no_fail_lines", "[FAIL]" not in output, "dry-run 报了前置 FAIL（见日志）")

    # build_all 有两版输出：旧版（3 档位直出）/ 新版（契约 §3 六阶段固定流水线）。
    new_flow = ("2/6 erb overlay" in output) or ("5/6 pack" in output)

    expected_profiles = declared.get("engine_try") or engine_try
    listed = _PROFILE_LINE_RE.findall(output)
    add("engine_profiles", listed == expected_profiles,
        "engine_try 期望 %s / dry-run 实得 %s" % (expected_profiles, listed))

    add("compile_command",
        ":tools:erbcc:compileCorpus" in output and "-PeratwForeignCorpus=1" in output,
        "编译命令缺 :tools:erbcc:compileCorpus 或 -PeratwForeignCorpus=1")
    add("pack_command",
        "pack_release.py" in output and "--foreign-corpus" in output,
        "出包命令缺 pack_release.py 或 --foreign-corpus")
    profile_ref = "ports\\%s\\profile.json" % port_id
    add("profile_binding",
        profile_ref in output or ("ports/%s/profile.json" % port_id) in output,
        "出包命令没绑 ports/%s/profile.json" % port_id)
    add("corpus_path", "ERATW_CORPUS=" in output, "编译命令缺 ERATW_CORPUS=")

    if new_flow:
        # 契约 §3 固定顺序：stage -> erb -> patches -> compile -> pack -> verify
        steps = ("1/6 stage", "2/6 erb overlay", "3/6 patches",
                 "4/6 compile", "5/6 pack", "6/6 verify")
        missing = [step for step in steps if step not in output]
        add("pipeline_steps", not missing,
            "固定流水线缺阶段：%s" % ", ".join(missing))
        add("verify_stage", "verify_apk_smoke.py" in output,
            "verify 阶段没接 devtools/verify_apk_smoke.py（契约 §4）")

    if declared.get("engine_profile"):
        add("engine_profile_declared",
            ("profile=%s" % declared["engine_profile"]) in output
            or declared["engine_profile"] in expected_profiles,
            "dry-run 的引擎档与 compat.yaml engine.profile=%s 不一致"
            % declared["engine_profile"])

    erb_names = declared.get("erb_names") or []
    if erb_names:
        missing = [name for name in erb_names if name not in output]
        add("erb_overlay", not missing,
            "compat.erb 声明的补层没出现在 dry-run：%s" % ", ".join(missing))
    elif new_flow:
        add("erb_overlay", ("erb: []" in output) or ("compat.erb 为空" in output),
            "无 erb 声明却没有「erb 为空」的显式说明")

    patch_names = declared.get("patch_names") or []
    if patch_names:
        missing = [name for name in patch_names if name not in output]
        add("patch_overlay", not missing,
            "compat.patches 声明的补丁没出现在 dry-run：%s" % ", ".join(missing))

    staged = ("compat-staging" in output) or ("构建期副本" in output)
    want_staging = bool(declared.get("declared")) and (
        int(declared.get("erb") or 0) > 0 or int(declared.get("patches") or 0) > 0)
    if want_staging:
        # 过渡态：compat.yaml 已声明补层，但 build_all 尚未消费该文件（lane-21 接线中）
        # ⇒ 记 TODO 不判红；一旦 build_all 开始读 compat.yaml（wired）仍不 staging，才算真回归。
        add("compat_staging", staged,
            "compat.yaml 声明 erb=%s/patch=%s 个补层，但 dry-run 没写构建期副本"
            "（%s）"
            % (declared.get("erb"), declared.get("patches"),
               "build_all 已消费 compat.yaml ⇒ 补层丢失（回归）" if build_all_wired
               else "TODO: 过渡态，build_all 尚未消费 compat.yaml（待 lane-21 接线）"),
            severity="fail" if build_all_wired else "todo")
    else:
        add("compat_staging", not staged,
            "无补层声明却出现构建期副本（dry-run 应逐字不变）")

    if declared.get("allowlist"):
        add("allowlist_mode",
            "-PcompileMode=compat" in output and "-PallowParseFailures=" in output,
            "compat.yaml 声明 allowlist=%s，但 dry-run 没走兼容档"
            "（缺 -PcompileMode=compat / -PallowParseFailures=）" % declared["allowlist"])
    elif new_flow:
        add("allowlist_mode", "allowlist：<strict>" in output,
            "无 allowlist 声明却没有「allowlist：<strict>」的显式说明")
    return checks


def _build_all_consumes_compat_yaml(repo: Path) -> bool:
    """build_all 是否已消费 ports/<id>/compat.yaml（契约目标态接线完成的判据）。

    未接线 = 过渡态：compat.yaml 里声明的补层还不会进 staging，记 TODO 不判红。
    接线后仍不 staging ⇒ 真回归。判据是源码里出现 compat.yaml 字样（lane-21 接线即满足）。
    """
    path = repo / BUILD_ALL_REL
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return False
    return "compat.yaml" in text or "COMPAT_YAML" in text


def stage_dry_run(repo: Path, row: dict, ctx: dict, report_dir: Path) -> dict:
    port_id = row["id"]
    build_all = repo / BUILD_ALL_REL
    if not build_all.is_file():
        return {"status": FAIL, "reason": "%s 不存在" % BUILD_ALL_REL, "duration_ms": 0}
    cmd = [_python(), str(build_all), "--dry-run", "--only", port_id]
    if ctx.get("games_file"):
        cmd += ["--games-file", str(ctx["games_file"])]
    if ctx.get("game_root_base"):
        cmd += ["--game-root-base", str(ctx["game_root_base"])]
    if ctx.get("out_root"):
        cmd += ["--out-dir", str(ctx["out_root"])]
    run = _run(cmd, cwd=repo, timeout=ctx["dry_run_timeout"],
               log_path=report_dir / ("dryrun-%s.log" % port_id))
    if run["rc"] != 0:
        return {
            "status": FAIL,
            "reason": "build_all --dry-run 退出码 %s：%s" % (run["rc"], _tail(run["out"])),
            "duration_ms": run["duration_ms"],
            "evidence": {"command": subprocess.list2cmdline(cmd), "exit": run["rc"]},
        }
    declared = _declared_compat(repo, port_id)
    wired = _build_all_consumes_compat_yaml(repo)
    checks = analyze_dry_run(run["out"], port_id, row["engine_try"], declared, wired)
    failed = [c for c in checks if not c["ok"] and c.get("severity", "fail") == "fail"]
    todos = [c for c in checks if not c["ok"] and c.get("severity") == "todo"]
    evidence = {"command": subprocess.list2cmdline(cmd), "exit": run["rc"],
                "build_all_wired": wired,
                "compat_yaml": declared if declared["declared"] else None,
                "checks": checks}
    if failed:
        return {
            "status": FAIL,
            "reason": "命令构造校验失败：" + "；".join(
                "%s(%s)" % (c["name"], c["detail"] or "不满足") for c in failed),
            "duration_ms": run["duration_ms"],
            "evidence": evidence,
        }
    if todos:
        return {
            "status": TODO,
            "reason": "过渡态（契约接口未接线，不判红）：" + "；".join(
                "%s(%s)" % (c["name"], c["detail"] or "未就绪") for c in todos),
            "duration_ms": run["duration_ms"],
            "evidence": evidence,
        }
    return {
        "status": PASS,
        "reason": "",
        "duration_ms": run["duration_ms"],
        "evidence": evidence,
    }


# ------------------------------------------------------------------ 阶段：compile（抢 build slot 真出包）

def _acquire_slot(ctx: dict) -> dict:
    script = Path(ctx["slot_script"])
    if not script.is_file():
        raise UsageError("--compile 需要共享 build slot 脚本（%s 不存在）："
                         "用 --slot-script 指定，或设 COMPAT_BUILD_SLOT" % script)
    return _run([_python(), str(script), "acquire", ctx["slot_name"],
                 "--timeout", str(ctx["slot_timeout"])],
                cwd=script.parent.parent, timeout=ctx["slot_timeout"] + 60)


def _release_slot(ctx: dict) -> None:
    script = Path(ctx["slot_script"])
    if script.is_file():
        _run([_python(), str(script), "release", ctx["slot_name"]],
             cwd=script.parent.parent, timeout=120, quiet=True)


def _find_existing_apk(repo: Path, row: dict, out_root: Path):
    """取 out/<id>/ 既有 APK：优先 build-result.json 指向的产物，否则取最新 *.apk。"""
    out_dir = out_root / row["id"]
    result = _read_json(out_dir / "build-result.json")
    if isinstance(result, dict):
        apk = result.get("apk") or ""
        if apk and Path(apk).is_file():
            return Path(apk), result
    if out_dir.is_dir():
        apks = sorted(out_dir.glob("*.apk"), key=lambda p: p.stat().st_mtime, reverse=True)
        if apks:
            return apks[0], result if isinstance(result, dict) else {}
    return None, result if isinstance(result, dict) else {}


def stage_compile(repo: Path, row: dict, ctx: dict, report_dir: Path) -> dict:
    port_id = row["id"]
    started = time.time()
    slot = _acquire_slot(ctx)
    if slot["rc"] != 0:
        return {
            "status": FAIL,
            "reason": "抢 build slot 失败（exit %s）：%s" % (slot["rc"], _tail(slot["out"])),
            "duration_ms": int((time.time() - started) * 1000),
        }
    try:
        build_all = repo / BUILD_ALL_REL
        log_path = report_dir / ("compile-%s.log" % port_id)
        cmd = [_python(), str(build_all), "--only", port_id]
        if ctx.get("games_file"):
            cmd += ["--games-file", str(ctx["games_file"])]
        if ctx.get("game_root_base"):
            cmd += ["--game-root-base", str(ctx["game_root_base"])]
        if ctx.get("out_root"):
            cmd += ["--out-dir", str(ctx["out_root"])]
        print("    [compile] 已抢到 build slot，开始出包（超时 %ss）" % ctx["compile_timeout"],
              flush=True)
        run = _run(cmd, cwd=repo, timeout=ctx["compile_timeout"], log_path=log_path)
        out_root = Path(ctx["out_root"]) if ctx.get("out_root") else (repo / OUT_ROOT_REL)
        out_dir = out_root / port_id
        result = _read_json(out_dir / "build-result.json") or {}
        evidence = {
            "command": subprocess.list2cmdline(cmd),
            "exit": run["rc"],
            "timeout": run["timeout"],
            "log": str(log_path),
            "build_result": {
                k: result.get(k) for k in
                ("status", "engine_profile", "compat_files", "degraded_slices",
                 "apk", "apk_bytes", "sha256", "reason", "started_at", "finished_at")
            },
            "attempts": [
                {k: att.get(k) for k in ("index", "profile", "status", "compile_exit",
                                         "pack_exit", "reason")}
                for att in (result.get("attempts") or []) if isinstance(att, dict)
            ],
        }
        if run["rc"] == 0 and result.get("status") == "PASS":
            return {
                "status": PASS,
                "reason": "",
                "duration_ms": int((time.time() - started) * 1000),
                "evidence": evidence,
            }
        reason = result.get("reason") or (
            "build_all 退出码 %s" % run["rc"] if run["rc"] != 0
            else "build-result.json 非 PASS")
        return {
            "status": FAIL,
            "reason": reason,
            "duration_ms": int((time.time() - started) * 1000),
            "evidence": evidence,
        }
    finally:
        _release_slot(ctx)
        print("    [compile] build slot 已释放", flush=True)


# ------------------------------------------------------------------ 阶段：smoke（lane-24 接口）

def stage_smoke(repo: Path, row: dict, ctx: dict, report_dir: Path,
                compile_stage: dict | None) -> dict:
    port_id = row["id"]
    script = Path(ctx.get("smoke_script") or (repo / VERIFY_SMOKE_REL))
    if not script.is_file():
        return {
            "status": TODO,
            "reason": "lane-24 接口未就绪：%s 不存在（契约 §4 verify_apk_smoke.py）"
                      % VERIFY_SMOKE_REL,
            "duration_ms": 0,
        }
    # 接口形状按契约 §4 固定；先探 --apk 是否存在，形状不符记 TODO 而不是误判 FAIL。
    probe = _run([_python(), str(script), "--help"], cwd=repo, timeout=60, quiet=True)
    if "--apk" not in probe["out"]:
        return {
            "status": TODO,
            "reason": "%s 的 CLI 与契约 §4 不符（缺 --apk）：%s"
                      % (VERIFY_SMOKE_REL, _tail(probe["out"], 4)),
            "duration_ms": 0,
        }
    out_root = Path(ctx["out_root"]) if ctx.get("out_root") else (repo / OUT_ROOT_REL)
    apk = None
    if compile_stage and compile_stage.get("status") == PASS:
        apk = Path(compile_stage["evidence"]["build_result"].get("apk") or "")
        if not apk.is_file():
            apk = None
    if apk is None:
        apk, _ = _find_existing_apk(repo, row, out_root)
    if apk is None:
        return {
            "status": TODO,
            "reason": "out/%s/ 没有可用 APK：先 --compile 出包，或把既有产物放回 out/%s/"
                      % (port_id, port_id),
            "duration_ms": 0,
        }
    json_out = report_dir / ("smoke-%s.json" % port_id)
    cmd = [_python(), str(script), "--apk", str(apk), "--json-out", str(json_out)]
    run = _run(cmd, cwd=repo, timeout=ctx["smoke_timeout"],
               log_path=report_dir / ("smoke-%s.log" % port_id))
    payload = _read_json(json_out) if json_out.is_file() else None
    evidence = {
        "command": subprocess.list2cmdline(cmd),
        "exit": run["rc"],
        "apk": str(apk),
        "apk_sha256": _sha256(apk),
        "apk_bytes": apk.stat().st_size,
    }
    if isinstance(payload, dict):
        evidence["json"] = {k: payload.get(k) for k in SMOKE_JSON_KEYS if k in payload}
    if run["rc"] == 0 and (not isinstance(payload, dict)
                           or payload.get("load_ok") is not False):
        return {
            "status": PASS,
            "reason": "",
            "duration_ms": run["duration_ms"],
            "evidence": evidence,
        }
    errors = ""
    if isinstance(payload, dict) and payload.get("errors"):
        errors = "; ".join(str(e) for e in payload["errors"][:5])
    return {
        "status": FAIL,
        "reason": "冒烟失败（exit %s）%s"
                  % (run["rc"], ("：" + errors) if errors
                     else "：" + (_tail(run["out"], 6) or "(无输出)")),
        "duration_ms": run["duration_ms"],
        "evidence": evidence,
    }


# ------------------------------------------------------------------ 汇总与渲染

def _port_verdict(stages: dict, strict: bool) -> str:
    statuses = [s.get("status") for s in stages.values()]
    if FAIL in statuses:
        return FAIL
    if TODO in statuses or NOT_RUN in statuses:
        return FAIL if strict else "PASS(TODO)"
    return PASS


def _summary(report: dict) -> dict:
    ports = report["ports"]
    stage_counts = {stage: {PASS: 0, FAIL: 0, TODO: 0, SKIP: 0, NOT_RUN: 0}
                    for stage in STAGES}
    for port in ports:
        for stage, item in port["stages"].items():
            status = item.get("status", NOT_RUN)
            bucket = stage_counts.setdefault(stage, {})
            bucket[status] = bucket.get(status, 0) + 1
    verdicts = [port["status"] for port in ports]
    return {
        "ports": len(ports),
        "pass": verdicts.count(PASS),
        "pass_todo": verdicts.count("PASS(TODO)"),
        "fail": verdicts.count(FAIL),
        "stages": stage_counts,
    }


def render_markdown(report: dict) -> str:
    lines = []
    lines.append("# 兼容回归闸报告（compat_regression.py）")
    lines.append("")
    lines.append("- 生成时间：`%s`" % report["generated_at"])
    lines.append("- 仓根：`%s`" % report["repo"])
    lines.append("- 版本：`%s` / Kotera pin `%s`%s"
                 % (report.get("repo_head") or "?", report.get("kotera_pin") or "?",
                    "（工作树有未提交改动）" if report.get("dirty") else ""))
    mode = report["mode"]
    lines.append("- 模式：validate + dry-run%s%s%s"
                 % (" + compile" if mode["compile"] else "",
                    " + smoke" if mode["smoke"] else "",
                    "（--strict：TODO 判失败）" if mode["strict"] else ""))
    summary = report["summary"]
    lines.append("- 结论：**%d 款** —— PASS %d / PASS(TODO) %d / FAIL %d"
                 % (summary["ports"], summary["pass"], summary["pass_todo"],
                    summary["fail"]))
    lines.append("")
    lines.append("## 矩阵")
    lines.append("")
    header = ["id", "engine_try", *STAGES, "结论"]
    lines.append("| " + " | ".join(header) + " |")
    lines.append("|" + "|".join(["---"] * len(header)) + "|")
    for port in report["ports"]:
        cells = [port["id"], "→".join(port["engine_try"]) or "-"]
        for stage in STAGES:
            item = port["stages"].get(stage)
            cells.append(item.get("status", "-") if item else "-")
        cells.append(port["status"])
        lines.append("| " + " | ".join(cells) + " |")
    lines.append("")
    failures = [p for p in report["ports"] if p["status"] == FAIL]
    if failures:
        lines.append("## 失败")
        lines.append("")
        for port in failures:
            lines.append("### %s" % port["id"])
            for stage, item in port["stages"].items():
                if item.get("status") == FAIL:
                    lines.append("- **%s**：%s" % (stage, item.get("reason") or "-"))
            lines.append("")
    todos = [p for p in report["ports"]
             if any(s.get("status") in (TODO, NOT_RUN) for s in p["stages"].values())]
    if todos:
        lines.append("## TODO / 未执行（契约接口未就绪，不阻塞其余阶段）")
        lines.append("")
        seen = {}
        for port in todos:
            for stage, item in port["stages"].items():
                if item.get("status") in (TODO, NOT_RUN):
                    seen.setdefault((stage, item.get("reason") or "-"), []).append(port["id"])
        for (stage, reason), ids in seen.items():
            lines.append("- **%s**（%s）：%s" % (stage, ", ".join(ids), reason))
        lines.append("")
    warnings = []
    for port in report["ports"]:
        for stage, item in port["stages"].items():
            for warning in item.get("warnings") or []:
                warnings.append("%s/%s：%s" % (port["id"], stage, warning))
    if warnings:
        lines.append("## 提示")
        lines.append("")
        for warning in warnings:
            lines.append("- " + warning)
        lines.append("")
    lines.append("## 阶段证据")
    lines.append("")
    for port in report["ports"]:
        for stage, item in port["stages"].items():
            evidence = item.get("evidence") or {}
            if not evidence:
                continue
            lines.append("### %s / %s" % (port["id"], stage))
            lines.append("")
            if "command" in evidence:
                lines.append("- 命令：`%s`" % evidence["command"])
            if "exit" in evidence:
                lines.append("- exit：%s" % evidence["exit"])
            if stage == "dry_run":
                for check in evidence.get("checks") or []:
                    if check["ok"]:
                        mark = "OK"
                    elif check.get("severity") == "todo":
                        mark = "TODO"
                    else:
                        mark = "FAIL"
                    lines.append("  - %s：%s%s"
                                 % (check["name"], mark,
                                    ("（%s）" % check["detail"])
                                    if check.get("detail") else ""))
            if stage == "compile" and evidence.get("build_result"):
                result = evidence["build_result"]
                lines.append("- build-result：status=%s profile=%s apk=%s sha256=%s"
                             % (result.get("status"), result.get("engine_profile"),
                                result.get("apk"), (result.get("sha256") or "")[:16]))
                for attempt in evidence.get("attempts") or []:
                    lines.append("  - attempt %s %s：%s"
                                 % (attempt.get("index"), attempt.get("profile"),
                                    attempt.get("status")))
            if stage == "smoke" and evidence.get("json"):
                payload = evidence["json"]
                lines.append("- 冒烟：load_ok=%s config_ok=%s probe_ok=%s"
                             % (payload.get("load_ok"), payload.get("config_ok"),
                                payload.get("probe_ok")))
            if stage == "validate":
                for check in evidence.get("checks") or []:
                    lines.append("  - %s：%s（%s）"
                                 % (check.get("check"), check.get("status"),
                                    (check.get("detail") or "")[:200]))
                if evidence.get("summary"):
                    lines.append("- validate 结论：%s" % evidence["summary"])
            lines.append("")
    return "\n".join(lines).rstrip() + "\n"


# ------------------------------------------------------------------ 主流程

def build_report(repo: Path, rows: list, ctx: dict, report_dir: Path) -> dict:
    stages_requested = ["validate", "dry_run"]
    if ctx["compile"]:
        stages_requested.append("compile")
    if ctx["smoke"]:
        stages_requested.append("smoke")
    report = {
        "schema": SCHEMA_VERSION,
        "tool": TOOL_NAME,
        "generated_at": now_iso(),
        "repo": str(repo),
        "repo_head": _git(repo, "rev-parse", "--short", "HEAD"),
        "kotera_pin": _git(repo, "rev-parse", "--short", "HEAD:Kotera"),
        "dirty": bool(_git(repo, "status", "--porcelain")),
        "mode": {"compile": ctx["compile"], "smoke": ctx["smoke"], "strict": ctx["strict"]},
        "stages_requested": stages_requested,
        "ports": [],
    }
    for index, row in enumerate(rows, start=1):
        port_id = row["id"]
        print("[%d/%d] %s" % (index, len(rows), port_id), flush=True)
        port_stages = {}
        port_stages["validate"] = stage_validate(repo, port_id, ctx, report_dir)
        _print_stage(port_id, "validate", port_stages["validate"])
        port_stages["dry_run"] = stage_dry_run(repo, row, ctx, report_dir)
        _print_stage(port_id, "dry_run", port_stages["dry_run"])
        if ctx["compile"]:
            port_stages["compile"] = stage_compile(repo, row, ctx, report_dir)
            _print_stage(port_id, "compile", port_stages["compile"])
        if ctx["smoke"]:
            port_stages["smoke"] = stage_smoke(repo, row, ctx, report_dir,
                                               port_stages.get("compile"))
            _print_stage(port_id, "smoke", port_stages["smoke"])
        report["ports"].append({
            "id": port_id,
            "engine_try": row["engine_try"],
            "game_root": row["game_root"],
            "stages": port_stages,
            "status": _port_verdict(port_stages, ctx["strict"]),
        })
    report["summary"] = _summary(report)
    report["ok"] = report["summary"]["fail"] == 0
    return report


def _print_stage(port_id: str, stage: str, item: dict) -> None:
    reason = item.get("reason") or ""
    print("  %-8s %-9s %-4s %6dms%s"
          % (port_id, stage, item.get("status", "?"), item.get("duration_ms", 0),
             ("  " + reason) if reason else ""), flush=True)


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        description="统一兼容回归闸：validate_port → build_all --dry-run → 可选出包 → 可选冒烟",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("--ids", default="", metavar="ID1,ID2",
                        help="只跑这些端口（逗号分隔，按给定顺序；缺省 = ports 全量）")
    parser.add_argument("--compile", action="store_true",
                        help="真出包（必须 --ids 且恰好一款；自动抢共享 build slot）")
    parser.add_argument("--smoke", action="store_true",
                        help="调 devtools/verify_apk_smoke.py（lane-24，契约 §4）")
    parser.add_argument("--strict", action="store_true",
                        help="TODO/未执行也判失败（CI 用）")
    parser.add_argument("--json-out", default="", metavar="PATH",
                        help="JSON 报告路径（缺省 %s/report.json）" % REPORT_DIR_REL)
    parser.add_argument("--md-out", default="", metavar="PATH",
                        help="Markdown 报告路径（缺省 %s/report.md）" % REPORT_DIR_REL)
    parser.add_argument("--games-file", default="", metavar="PATH",
                        help="游戏清单（缺省 <repo>/%s；透传 build_all）" % GAMES_FILE_REL)
    parser.add_argument("--game-root-base", default="", metavar="DIR",
                        help="游戏根基址（透传 build_all --game-root-base）")
    parser.add_argument("--out-root", default="", metavar="DIR",
                        help="产物根（透传 build_all --out-dir）")
    parser.add_argument("--validate-script", default="", metavar="PATH",
                        help="覆盖 %s 路径（lane-21 接口）" % VALIDATE_PORT_REL)
    parser.add_argument("--smoke-script", default="", metavar="PATH",
                        help="覆盖 %s 路径（lane-24 接口）" % VERIFY_SMOKE_REL)
    parser.add_argument("--slot-script", default=os.environ.get("COMPAT_BUILD_SLOT", ""),
                        metavar="PATH",
                        help="共享 build slot 脚本（缺省 $COMPAT_BUILD_SLOT 或 %s）"
                             % DEFAULT_SLOT_SCRIPT)
    parser.add_argument("--slot-name", default=DEFAULT_SLOT_NAME, metavar="NAME",
                        help="build slot owner 名（缺省 %s）" % DEFAULT_SLOT_NAME)
    parser.add_argument("--slot-timeout", type=int, default=1200, metavar="SEC",
                        help="等 build slot 的超时（缺省 1200s）")
    parser.add_argument("--compile-timeout", type=int, default=2400, metavar="SEC",
                        help="单款出包超时（缺省 2400s）")
    parser.add_argument("--dry-run-timeout", type=int, default=180, metavar="SEC",
                        help="build_all --dry-run 超时（缺省 180s）")
    parser.add_argument("--validate-timeout", type=int, default=600, metavar="SEC",
                        help="validate_port 超时（缺省 600s）")
    parser.add_argument("--smoke-timeout", type=int, default=900, metavar="SEC",
                        help="冒烟超时（缺省 900s）")
    parser.add_argument("--quiet", action="store_true", help="少打印（只留阶段结论）")
    args = parser.parse_args(argv)

    repo = repo_root()
    if not (repo / BUILD_ALL_REL).is_file():
        print("[compat_regression] 不是 EraPorter 仓根（缺 %s）：%s"
              % (BUILD_ALL_REL, repo), file=sys.stderr)
        return 2
    try:
        rows = read_games(repo, Path(args.games_file).resolve() if args.games_file else None)
        rows = select_rows(rows, args.ids)
    except UsageError as exc:
        print("[compat_regression] %s" % exc, file=sys.stderr)
        return 2
    if args.compile:
        if not args.ids.strip():
            print("[compat_regression] --compile 必须配 --ids（只对单款真出包）",
                  file=sys.stderr)
            return 2
        if len(rows) != 1:
            print("[compat_regression] --compile 只允许单款：--ids 给了 %d 款" % len(rows),
                  file=sys.stderr)
            return 2
    if args.compile:
        slot_script = Path(args.slot_script or DEFAULT_SLOT_SCRIPT)
        if not slot_script.is_file():
            print("[compat_regression] --compile 需要共享 build slot 脚本（%s 不存在）："
                  "用 --slot-script 指定，或设 COMPAT_BUILD_SLOT" % slot_script,
                  file=sys.stderr)
            return 2
    report_dir = repo / REPORT_DIR_REL
    ctx = {
        "compile": args.compile,
        "smoke": args.smoke,
        "strict": args.strict,
        "games_file": Path(args.games_file).resolve() if args.games_file else None,
        "game_root_base": args.game_root_base or None,
        "out_root": Path(args.out_root).resolve() if args.out_root else None,
        "validate_script": args.validate_script or "",
        "smoke_script": args.smoke_script or "",
        "slot_script": args.slot_script or DEFAULT_SLOT_SCRIPT,
        "slot_name": args.slot_name,
        "slot_timeout": args.slot_timeout,
        "compile_timeout": args.compile_timeout,
        "dry_run_timeout": args.dry_run_timeout,
        "validate_timeout": args.validate_timeout,
        "smoke_timeout": args.smoke_timeout,
    }
    report_dir.mkdir(parents=True, exist_ok=True)

    print("[compat_regression] 仓根 %s" % repo, flush=True)
    print("[compat_regression] 端口 %d 款；阶段 %s"
          % (len(rows), " + ".join(["validate", "dry_run"]
                                   + (["compile"] if args.compile else [])
                                   + (["smoke"] if args.smoke else []))), flush=True)
    try:
        report = build_report(repo, rows, ctx, report_dir)
    except UsageError as exc:
        print("[compat_regression] %s" % exc, file=sys.stderr)
        return 2
    summary = report["summary"]

    json_path = Path(args.json_out).resolve() if args.json_out else (report_dir / "report.json")
    md_path = Path(args.md_out).resolve() if args.md_out else (report_dir / "report.md")
    _write(json_path, json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    _write(md_path, render_markdown(report))

    print("", flush=True)
    print("== 汇总 ==", flush=True)
    for port in report["ports"]:
        print("  %-16s %-10s %s"
              % (port["id"], port["status"],
                 "  ".join("%s=%s" % (stage, item.get("status"))
                           for stage, item in port["stages"].items())), flush=True)
    print("", flush=True)
    print("[compat_regression] 结论：%d 款 —— PASS %d / PASS(TODO) %d / FAIL %d"
          % (summary["ports"], summary["pass"], summary["pass_todo"], summary["fail"]),
          flush=True)
    print("[compat_regression] JSON：%s" % json_path, flush=True)
    print("[compat_regression] MD：%s" % md_path, flush=True)
    return 0 if summary["fail"] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
