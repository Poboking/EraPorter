#!/usr/bin/env python3
"""批量出包驱动：读 batch/games.tsv，逐游戏「清 erbc → 编语料 → 出 APK → 收产物」。

一条命令把 C:/game 下的十几款 era 游戏批量出成安卓包::

    python batch/build_all.py                     # 全量（按 games.tsv 顺序，串行）
    python batch/build_all.py --only eraav,rorona # 只出几款
    python batch/build_all.py --resume            # 断点续跑：跳过已 PASS 的
    python batch/build_all.py --dry-run           # 只打印将要跑的编译/出包命令
    python batch/build_all.py --doctor            # 环境体检（不编译、不出包）

每款游戏的流程（与 eratw-pocket 既有出包链一致，本工具只做编排，不改 app/platform 源码）：

1. 清产物：删 Kotera/tools/erbcc/build/erbc-out（避免上一款游戏的 erbc 串味）、
   Kotera/tools/erbcc/build/engine-report.json、仓内 build/engine-compat/engine-report.json；
2. 编语料：cwd=Kotera，跑 Kotera 自己的 gradle wrapper
   ":tools:erbcc:compileCorpus -PeratwEngineProfile=<档>"，环境变量
   ERATW_CORPUS=<游戏根>/ERB；
3. 引擎档回退：编译失败 / 出包失败时，按 games.tsv 的 engine_try 顺序换下一档重来
   （每档日志分开写）；
4. 出包：devtools/pack_release.py 第三方通道（--foreign-corpus --offline
   --no-update --allow-debug-sign），APK 与 .sha256.txt 直接归档到 out/<id>/；
5. 落账：写 out/<id>/build-result.json（机器可读）、out/<id>/build.log（全程日志）、
   out/MANIFEST.tsv（manifest.py 生成），并回写 games.tsv 的 status/notes。

失败不中断：某一款 FAIL 后继续下一款；FAIL 原因写 games.tsv 的 notes 与 build-result.json。
断点续跑看 games.tsv 的 status（PASS 且产物仍在才跳过）。

本脚本只用 Python 标准库；出包本体（gradle / pack_release.py）由子进程拉起。
出包期间不要同机并行其它 Gradle 构建（1 GiB 资源链与全量编译会互相拖到十几分钟）。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

SCHEMA_VERSION = 1

TSV_COLUMNS = ("id", "game_root", "app_label", "application_id", "engine_try", "status", "notes")
TSV_HEADER = "\t".join(TSV_COLUMNS)

# 三个引擎档的唯一出处 = Kotera/specs/engine-profiles.input.yaml 的 targets 段
# （profile -> engine + stamp_version）。这里只做「档位 id -> 配置三键」的投影，
# 不另造事实：新增档位要先改 specs，再同步本表。
ENGINE_PROFILES = {
    "v24_1824": {"schema": 1, "engine": "v24", "version": "1824+v24"},
    "em_ee_1824_v22": {"schema": 1, "engine": "em_ee", "version": "1824+v22+EMv18+EEv57"},
    "snake_4981": {"schema": 1, "engine": "snake", "version": "4.981"},
}
DEFAULT_TRY_ORDER = ("v24_1824", "em_ee_1824_v22", "snake_4981")

DEFAULT_GAME_ROOT_BASE = r"C:\game"
DEFAULT_OUT_DIR_NAME = "out"
MAX_NOTES_CHARS = 600

# 归档名：<stem>-<versionName>+<versionCode>-<git7[-dirty]>-<kind>-<sha8>.apk
# （devtools/pack_release.py 的 archive_apk 生成；git 段可能带 -dirty）
APK_NAME_RE = re.compile(
    r"^(?P<stem>.+)-(?P<vname>\d+(?:\.\d+){0,2})\+(?P<vcode>\d+)-"
    r"(?P<git>.+)-(?P<kind>full|noassets|skipassets|erbconly)-(?P<sha8>[0-9a-f]{8})\.apk$"
)
ID_RE = re.compile(r"^[a-z][a-z0-9_-]*$")
APP_ID_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")


class SetupError(RuntimeError):
    """环境/参数不满足出包前提（不进入逐游戏循环）。"""


# ------------------------------------------------------------------ 基础工具

def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def now_stamp() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S%z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def human_bytes(num: int) -> str:
    value = float(num)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if value < 1024.0 or unit == "TiB":
            return ("%.1f %s" % (value, unit)) if unit != "B" else ("%d B" % num)
        value /= 1024.0
    return "%d B" % num


def _one_line(text: str, limit: int = 160) -> str:
    """把多行/长文本压成一行（写 games.tsv 用；TSV 不允许换行与制表符）。"""
    flat = " ".join(str(text).replace("\t", " ").split())
    if len(flat) > limit:
        flat = flat[: limit - 1] + "…"
    return flat


def _rmtree(path: Path) -> bool:
    """尽力删目录；不存在算成功。"""
    if not path.exists():
        return True
    try:
        shutil.rmtree(path, ignore_errors=False)
        return True
    except FileNotFoundError:
        return True
    except OSError:
        shutil.rmtree(path, ignore_errors=True)
        return not path.exists()


# ------------------------------------------------------------------ 日志

class RunLog:
    """一条日志同时写控制台与文件；子进程输出也经它落盘。

    build.log 是全程日志；每个引擎档再挂一个 attempt-<n>-<profile>.log（attach_attempt），
    这样「每档日志分开写」与「每步输出都进 build.log」两个要求同时满足。
    """

    def __init__(self, path: Path | None) -> None:
        self.path = path
        self._fh = None
        self._attempt_fh = None
        self._lock = threading.Lock()
        if path is not None:
            path.parent.mkdir(parents=True, exist_ok=True)
            self._fh = open(path, "w", encoding="utf-8", newline="\n")

    @staticmethod
    def _open(path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        return open(path, "w", encoding="utf-8", newline="\n")

    def attach_attempt(self, path: Path) -> None:
        with self._lock:
            if self._attempt_fh is not None:
                self._attempt_fh.close()
            self._attempt_fh = self._open(path)

    def detach_attempt(self) -> None:
        with self._lock:
            if self._attempt_fh is not None:
                self._attempt_fh.close()
                self._attempt_fh = None

    def write(self, text: str = "", echo: bool = True) -> None:
        with self._lock:
            if self._fh is not None:
                self._fh.write(text + "\n")
                self._fh.flush()
            if self._attempt_fh is not None:
                self._attempt_fh.write(text + "\n")
                self._attempt_fh.flush()
        if echo:
            try:
                print(text)
            except UnicodeEncodeError:
                print(text.encode("utf-8", "replace").decode("utf-8", "replace"))

    def section(self, title: str) -> None:
        self.write("")
        self.write("=" * 78)
        self.write(title)
        self.write("=" * 78)

    def close(self) -> None:
        with self._lock:
            for attr in ("_attempt_fh", "_fh"):
                fh = getattr(self, attr)
                if fh is not None:
                    fh.close()
                    setattr(self, attr, None)


def _pump(pipe, log: RunLog, tail: list, lock: threading.Lock) -> None:
    try:
        for line in pipe:
            line = line.rstrip("\r\n")
            log.write("  " + line)
            with lock:
                tail.append(line)
                if len(tail) > 200:
                    del tail[0]
    finally:
        try:
            pipe.close()
        except Exception:
            pass


def run_streaming(cmd: list, cwd: Path, env: dict, log: RunLog) -> tuple:
    """跑子进程并把两路输出逐行转进日志；返回 (exit_code, 末 200 行)。"""
    printable = subprocess.list2cmdline([str(c) for c in cmd])
    log.write("[cmd] " + printable)
    log.write("[cwd] " + str(cwd))
    tail: list = []
    lock = threading.Lock()
    try:
        proc = subprocess.Popen(
            [str(c) for c in cmd], cwd=str(cwd), env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, encoding="utf-8", errors="replace", bufsize=1,
        )
    except OSError as exc:
        log.write("[cmd] 启动失败：%s" % exc)
        return 127, ["启动失败：%s" % exc]
    threads = [
        threading.Thread(target=_pump, args=(proc.stdout, log, tail, lock), daemon=True),
        threading.Thread(target=_pump, args=(proc.stderr, log, tail, lock), daemon=True),
    ]
    for t in threads:
        t.start()
    code = proc.wait()
    for t in threads:
        t.join()
    return code, tail


# ------------------------------------------------------------------ games.tsv

def read_games(path: Path) -> list:
    if not path.is_file():
        raise SetupError("找不到游戏清单：%s" % path)
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise SetupError("读不到游戏清单 %s：%s" % (path, exc))
    lines = [ln for ln in text.splitlines() if ln.strip()]
    if not lines:
        raise SetupError("游戏清单为空：%s" % path)
    header = lines[0].split("\t")
    if header != list(TSV_COLUMNS):
        raise SetupError(
            "游戏清单表头不符：期望 %s，实际 %s" % (list(TSV_COLUMNS), header))
    rows = []
    seen = set()
    for lineno, line in enumerate(lines[1:], start=2):
        parts = line.split("\t")
        if len(parts) != len(TSV_COLUMNS):
            raise SetupError(
                "%s:%d 列数 %d != %d（制表符分隔，notes 里不许有制表符）"
                % (path, lineno, len(parts), len(TSV_COLUMNS)))
        row = dict(zip(TSV_COLUMNS, parts))
        if not ID_RE.match(row["id"]):
            raise SetupError("%s:%d 非法 id %r（小写字母开头，只含 a-z0-9_-）"
                             % (path, lineno, row["id"]))
        if row["id"] in seen:
            raise SetupError("%s:%d id 重复：%s" % (path, lineno, row["id"]))
        seen.add(row["id"])
        if not APP_ID_RE.match(row["application_id"]):
            raise SetupError("%s:%d application_id 不是合法包名：%r"
                             % (path, lineno, row["application_id"]))
        if not row["game_root"].strip():
            raise SetupError("%s:%d game_root 为空" % (path, lineno))
        profiles = [p.strip() for p in row["engine_try"].split(",") if p.strip()]
        if not profiles:
            raise SetupError("%s:%d engine_try 为空" % (path, lineno))
        for prof in profiles:
            if prof not in ENGINE_PROFILES:
                raise SetupError(
                    "%s:%d engine_try 里有未知档位 %r（可选 %s）"
                    % (path, lineno, prof, sorted(ENGINE_PROFILES)))
        rows.append(row)
    if not rows:
        raise SetupError("游戏清单没有数据行：%s" % path)
    return rows


def write_games(path: Path, rows: list) -> None:
    payload = [TSV_HEADER]
    for row in rows:
        payload.append("\t".join(str(row.get(col, "")) for col in TSV_COLUMNS))
    text = "\n".join(payload) + "\n"
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(text, encoding="utf-8", newline="\n")
    os.replace(tmp, path)


def resolve_game_root(base: Path, value: str) -> Path:
    """games.tsv 的 game_root：相对路径按 --game-root-base 解析；绝对路径原样。"""
    raw = Path(value.strip())
    return raw if raw.is_absolute() else (base / raw)


def note_run(notes: str, status: str, profile: str, reason: str) -> str:
    """notes 里保留静态说明，只替换上一次的 run 记录（避免多次运行无限膨胀）。"""
    segments = [seg for seg in notes.split(" ; ") if not seg.startswith("run ")]
    short = _one_line(reason, 120) if reason else "-"
    segments.append("run %s %s %s %s" % (now_stamp(), status, profile or "-", short))
    text = " ; ".join(seg for seg in segments if seg)
    return text[:MAX_NOTES_CHARS]


# ------------------------------------------------------------------ 引擎档 / 配置

def engine_config_for(profile: str) -> dict:
    cfg = ENGINE_PROFILES.get(profile)
    if cfg is None:
        raise SetupError("未知引擎档：%r" % profile)
    return dict(cfg)


def write_engine_config(path: Path, profile: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(engine_config_for(profile), ensure_ascii=False, indent=2) + "\n",
                    encoding="utf-8", newline="\n")
    return path


# ------------------------------------------------------------------ 环境

def resolve_toolchain(base_env: dict, log: RunLog) -> dict:
    """补齐 JAVA_HOME / ANDROID_HOME（缺了直接 SetupError，别把 gradle 的报错留给人猜）。"""
    env = dict(base_env)

    def _valid_java(home: str) -> bool:
        return bool(home) and (Path(home) / "bin" / "java.exe").is_file()

    if not _valid_java(env.get("JAVA_HOME", "")):
        for cand in (r"C:\DSH\jdk17", r"C:\Program Files\Eclipse Adoptium\jdk-17",
                     os.path.expanduser(r"~\.jdks\temurin-17")):
            if _valid_java(cand):
                env["JAVA_HOME"] = cand
                log.write("[env] JAVA_HOME 未设/无效，自动采用 %s" % cand)
                break
    if not _valid_java(env.get("JAVA_HOME", "")):
        raise SetupError(
            "找不到 JDK 17：设置 JAVA_HOME 指向 JDK 17（AGP 8.8.2 需要 JDK 17），"
            "或用批处理工具所在机器的 .tooling/jdk-17。当前 JAVA_HOME=%r"
            % env.get("JAVA_HOME"))

    sdk = env.get("ANDROID_HOME", "") or env.get("ANDROID_SDK_ROOT", "")
    if not sdk or not Path(sdk).is_dir():
        for cand in (r"C:\DSH\android-sdk", os.path.expanduser(r"~\AppData\Local\Android\Sdk")):
            if Path(cand).is_dir():
                sdk = cand
                env["ANDROID_HOME"] = cand
                env.setdefault("ANDROID_SDK_ROOT", cand)
                log.write("[env] ANDROID_HOME 未设/无效，自动采用 %s" % cand)
                break
    if not sdk or not Path(sdk).is_dir():
        raise SetupError(
            "找不到 Android SDK：设置 ANDROID_HOME（需要平台/构建工具/build-tools），"
            "或在 local.properties 里写 sdk.dir=<SDK 路径>")

    env.setdefault("PYTHONIOENCODING", "utf-8")
    env.setdefault("PYTHONUTF8", "1")
    # 与 pack_release 的 toolchain_env 同口径：子进程一律 UTF-8，中文体检信息不落成乱码。
    jt = (env.get("JAVA_TOOL_OPTIONS") or "").strip()
    if "stdout.encoding" not in jt:
        env["JAVA_TOOL_OPTIONS"] = (jt + " " if jt else "") + (
            "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8")
    return env


class SpecsBridge:
    """给 devtools 的 python 出包链补 specs/ 视图（本项目仓布局的已知缺口）。

    背景：devtools/pack_release.py 与 engine_compat.py 按「app 仓根/specs/」读引擎身份表
    （eratw-android 单仓时代的路径），而本仓是 app 仓 + Kotera 子模块，身份表在
    Kotera/specs/。本桥在出包子进程期间把 <repo>/specs 临时接到 Kotera/specs，结束后
    立刻摘除，不修改任何 devtools 源码、不落任何常驻文件。

    安全边界：
      - 只有 <repo>/specs 不存在时才建；已存在（人工放了一份）就原样用，绝不覆盖/删除；
      - 只在 <repo>/Kotera/specs 存在时建（子模块没检出则明确报错）；
      - 退出时只删「本对象创建的」那个链接（os.rmdir，卸 junction 不会删目标内容）。
    """

    def __init__(self, repo: Path, log: RunLog) -> None:
        self.repo = repo
        self.log = log
        self.link = repo / "specs"
        self.target = repo / "Kotera" / "specs"
        self.created = False
        self.mode = ""

    def __enter__(self) -> "SpecsBridge":
        if self.link.exists() or self.link.is_symlink():
            self.mode = "existing"
            self.log.write("[specs] 已存在 %s（%s），原样使用"
                           % (self.link, "junction" if self._is_junction(self.link) else "目录"))
            return self
        if not self.target.is_dir():
            raise SetupError(
                "Kotera 子模块没检出：缺 %s（先 git submodule update --init --recursive）"
                % self.target)
        ok = self._make_junction(self.link, self.target)
        if not ok:
            raise SetupError(
                "建 specs 桥失败：%s -> %s（devtools 出包链需要 app 仓根下的 specs/；"
                "可手工 mklink /J specs Kotera\\specs，或跑 --doctor 看原因）"
                % (self.link, self.target))
        self.created = True
        self.mode = "junction"
        self.log.write("[specs] 临时桥 %s -> %s（出包结束后自动摘除）"
                       % (self.link, self.target))
        return self

    def __exit__(self, exc_type, exc, tb) -> bool:
        if self.created:
            try:
                os.rmdir(self.link)
                self.log.write("[specs] 临时桥已摘除：%s" % self.link)
            except OSError as exc:
                self.log.write("[specs] 警告：临时桥摘除失败（%s）：%s" % (self.link, exc))
        return False

    @staticmethod
    def _is_junction(path: Path) -> bool:
        checker = getattr(os.path, "isjunction", None)
        if checker is not None:
            try:
                return bool(checker(path))
            except OSError:
                return False
        try:
            return os.path.normcase(os.path.realpath(path)) != os.path.normcase(str(path))
        except OSError:
            return False

    @staticmethod
    def _make_junction(link: Path, target: Path) -> bool:
        if os.name != "nt":
            try:
                os.symlink(target, link, target_is_directory=True)
                return link.exists()
            except OSError:
                return False
        try:
            proc = subprocess.run(
                ["cmd", "/c", "mklink", "/J", str(link), str(target)],
                capture_output=True, text=True, encoding="utf-8", errors="replace")
        except OSError:
            return False
        return bool(link.is_dir()) and proc.returncode == 0


# ------------------------------------------------------------------ 单款出包

def clear_stale_artifacts(repo: Path, erbc_dir: Path, out_dir: Path, log: RunLog) -> None:
    """清掉上一款/上一档的产物，避免 erbc 与引擎报告串味。"""
    engine_root = repo / "Kotera"
    targets = [
        erbc_dir,
        engine_root / "tools" / "erbcc" / "build" / "engine-report.json",
        repo / "build" / "engine-compat" / "engine-report.json",
    ]
    for target in targets:
        try:
            target.resolve().relative_to(repo.resolve())
        except (ValueError, OSError):
            log.write("[clean] 跳过仓外路径：%s" % target)
            continue
        if target.is_dir():
            ok = _rmtree(target)
        elif target.exists():
            try:
                target.unlink()
                ok = True
            except OSError:
                ok = False
        else:
            ok = True
        log.write("[clean] %s %s" % ("删除" if ok else "删除失败", target))
    # 本次要重新出包：旧的 APK/sha/结果先清掉，避免 manifest 认错旧包。
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale in out_dir.glob("*.apk"):
        try:
            stale.unlink()
        except OSError:
            pass
    for stale in out_dir.glob("*.apk.sha256.txt"):
        try:
            stale.unlink()
        except OSError:
            pass
    result = out_dir / "build-result.json"
    if result.exists():
        try:
            result.unlink()
        except OSError:
            pass


def compile_corpus(repo: Path, profile: str, game_root: Path, erbc_dir: Path,
                   env: dict, log: RunLog) -> tuple:
    """跑 :tools:erbcc:compileCorpus；返回 (exit_code, erbc program 路径或 None, tail)。"""
    gradlew = repo / "Kotera" / "gradlew.bat"
    if not gradlew.is_file():
        raise SetupError("缺 Kotera gradle wrapper：%s" % gradlew)
    cmd = [
        "cmd", "/c", str(gradlew),
        "--configure-on-demand",
        ":tools:erbcc:compileCorpus",
        "-PeratwEngineProfile=%s" % profile,
        # 第三方语料根不是 eraTW 补丁表的根：显式声明，编译面整表不适用
        # （与 pack --foreign-corpus 同义，避免 eraTW 补丁目标缺席被判红）。
        "-PeratwForeignCorpus=1",
    ]
    run_env = dict(env)
    run_env["ERATW_CORPUS"] = str(game_root / "ERB")
    run_env["ERATW_GAMEDIR"] = str(game_root)
    code, tail = run_streaming(cmd, repo / "Kotera", run_env, log)
    program = erbc_dir / "erbc.v1" / "program.erbc"
    manifest = erbc_dir / "erbc.v1" / "manifest.txt"
    if code == 0 and not (program.is_file() and manifest.is_file()):
        log.write("[compile] gradle 退出 0 但产物不全：program.erbc=%s manifest=%s"
                  % (program.is_file(), manifest.is_file()))
        code = 1
    return code, (program if program.is_file() else None), tail


def copy_engine_report(repo: Path, log: RunLog) -> bool:
    """把 erbcc 的引擎缺口报告搬到 pack_release 认的落点。

    pack_release 的候选路径里第一条是 <app 仓>/build/engine-compat/engine-report.json；
    本仓 erbcc 产物在 Kotera/tools/erbcc/build/engine-report.json —— 出包前搬一份。
    """
    src = repo / "Kotera" / "tools" / "erbcc" / "build" / "engine-report.json"
    dst = repo / "build" / "engine-compat" / "engine-report.json"
    if not src.is_file():
        log.write("[engine-report] 警告：找不到 %s（出包体检会因缺报告判红）" % src)
        return False
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)
    log.write("[engine-report] %s -> %s" % (src, dst))
    return True


def pack_command(repo: Path, game_row: dict, game_root: Path, profile_cfg: Path,
                 out_dir: Path) -> list:
    return [
        sys.executable,
        str(repo / "devtools" / "pack_release.py"),
        "--game-root", str(game_root),
        "--shell-profile", str(repo / "ports" / game_row["id"] / "profile.json"),
        "--engine-config", str(profile_cfg),
        "--foreign-corpus",
        "--offline",
        "--no-update",
        "--allow-debug-sign",
        "--out", str(out_dir),
    ]


def run_pack(repo: Path, game_row: dict, game_root: Path, profile_cfg: Path,
             out_dir: Path, erbc_dir: Path, env: dict, log: RunLog) -> tuple:
    cmd = pack_command(repo, game_row, game_root, profile_cfg, out_dir)
    run_env = dict(env)
    run_env["ERATW_CORPUS"] = str(game_root / "ERB")
    run_env["ERATW_GAMEDIR"] = str(game_root)
    run_env["ERATW_ERBC_DIR"] = str(erbc_dir / "erbc.v1")
    return run_streaming(cmd, repo, run_env, log)


def parse_apk_name(name: str) -> dict | None:
    m = APK_NAME_RE.match(name)
    if not m:
        return None
    return m.groupdict()


def harvest_apk(repo: Path, out_dir: Path, log: RunLog, allow_gradle_copy: bool) -> tuple:
    """从 out/<id>/ 找本次归档的 APK；健康检查失败时从 gradle 输出目录抢救一份。

    返回 (apk_path或None, sha256或"")。APK 名形如 <stem>-<ver>+<code>-<git>-<kind>-<sha8>.apk。
    """
    candidates = []
    for apk in out_dir.glob("*.apk"):
        if apk.name.startswith("."):
            continue
        info = parse_apk_name(apk.name)
        candidates.append((apk.stat().st_mtime, apk, info))
    if candidates:
        candidates.sort(key=lambda item: item[0], reverse=True)
        _mtime, apk, info = candidates[0]
        sha = sha256_file(apk)
        if info and info.get("sha8") and not sha.startswith(info["sha8"]):
            log.write("[harvest] 警告：APK 实际 sha256 前缀 %s 与归档名里的 %s 不符"
                      % (sha[:8], info["sha8"]))
        sha_file = apk.with_name(apk.name + ".sha256.txt")
        if not sha_file.is_file():
            sha_file.write_text("%s  %s\n" % (sha, apk.name), encoding="utf-8", newline="\n")
            log.write("[harvest] 补写 %s" % sha_file)
        return apk, sha
    if not allow_gradle_copy:
        return None, ""
    gradle_apk = repo / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    if not gradle_apk.is_file():
        return None, ""
    sha = sha256_file(gradle_apk)
    dst = out_dir / ("%s-healthfail-%s.apk" % (out_dir.name, sha[:8]))
    shutil.copy2(gradle_apk, dst)
    dst.with_name(dst.name + ".sha256.txt").write_text(
        "%s  %s\n" % (sha, dst.name), encoding="utf-8", newline="\n")
    log.write("[harvest] 出包体检未过，但仍从 gradle 输出抢救出 APK：%s" % dst)
    return dst, sha


def write_build_result(out_dir: Path, payload: dict) -> Path:
    path = out_dir / "build-result.json"
    tmp = out_dir / ("build-result.json.tmp-%d" % os.getpid())
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
                   encoding="utf-8", newline="\n")
    os.replace(tmp, path)
    return path


def classify_pack_failure(code: int, tail: list) -> tuple:
    """pack 失败 → (是否值得换档重试, 原因)。

    判定口径：
      - 0 = 成功；
      - 2 = 配置不合格（缺游戏根/配置坏/缺令牌等，确定性）⇒ 不重试；
      - 3 = 包已出但体检不过；只有「引擎报告与配置不符」这类与档位相关的才换档，
        其余（缺 RT2 内置资产、签名、端点等确定性体检）换档也修不好 ⇒ 不重试；
      - 1 / 其它 = 构建失败，可能是档位导致（编译期差异）⇒ 重试下一档。
    """
    text = "\n".join(tail)
    if code == 2:
        return False, "pack 配置不合格（exit 2）"
    if code == 3:
        profile_related = ("引擎报告" in text) or ("engine-report" in text) or ("印章" in text)
        reason = "出包体检不通过（exit 3）"
        if "包型与预期不符" in text:
            reason = "包型体检不通过（exit 3；确定性，换档无用）"
        return bool(profile_related), reason
    if code == 0:
        return False, ""
    return True, "构建失败（exit %d）" % code


def build_one(repo: Path, row: dict, game_root: Path, out_dir: Path, env: dict,
              log: RunLog) -> dict:
    """跑一款游戏的全部档位尝试；返回结果 dict（同时写 build.log / build-result.json）。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    erbc_dir = repo / "Kotera" / "tools" / "erbcc" / "build" / "erbc-out"
    profiles = [p.strip() for p in row["engine_try"].split(",") if p.strip()]
    attempts = []
    chosen = ""
    apk = None
    sha = ""
    exit_code = None
    reason = ""
    started = now_stamp()

    for index, profile in enumerate(profiles, start=1):
        log.section("[%s] 档位尝试 %d/%d：%s" % (row["id"], index, len(profiles), profile))
        attempt_log = out_dir / ("attempt-%d-%s.log" % (index, profile))
        attempt = {
            "index": index,
            "profile": profile,
            "log": attempt_log.name,
            "compile_exit": None,
            "pack_exit": None,
            "status": "PENDING",
            "reason": "",
        }
        attempts.append(attempt)
        log.attach_attempt(attempt_log)
        try:
            clear_stale_artifacts(repo, erbc_dir, out_dir, log)
            profile_cfg = write_engine_config(out_dir / ("engine.config.%s.json" % profile),
                                              profile)
            log.write("[config] 引擎配置 %s：%s"
                      % (profile_cfg, json.dumps(ENGINE_PROFILES[profile], ensure_ascii=False)))

            compile_exit, program, _tail = compile_corpus(
                repo, profile, game_root, erbc_dir, env, log)
            attempt["compile_exit"] = compile_exit
            if compile_exit != 0 or program is None:
                reason = "语料编译失败（exit %s）" % compile_exit
                attempt["status"] = "COMPILE_FAIL"
                attempt["reason"] = reason
                log.write("[%s] %s，换下一档" % (row["id"], reason))
                continue

            copy_engine_report(repo, log)
            pack_exit, pack_tail = run_pack(repo, row, game_root, profile_cfg, out_dir,
                                            erbc_dir, env, log)
            attempt["pack_exit"] = pack_exit
            exit_code = pack_exit
            if pack_exit == 0:
                attempt["status"] = "PASS"
                attempt["reason"] = ""
                chosen = profile
                reason = ""
                apk, sha = harvest_apk(repo, out_dir, log, allow_gradle_copy=False)
                log.write("[%s] 档位 %s 出包成功：%s（%s）"
                          % (row["id"], profile, apk,
                             human_bytes(apk.stat().st_size) if apk else "无产物"))
                break

            retry, fail_reason = classify_pack_failure(pack_exit, pack_tail)
            attempt["status"] = "PACK_FAIL"
            attempt["reason"] = fail_reason
            reason = fail_reason
            apk, sha = harvest_apk(repo, out_dir, log, allow_gradle_copy=True)
            log.write("[%s] 档位 %s %s（%s）；%s"
                      % (row["id"], profile, fail_reason,
                         "APK 已抢救" if apk else "无产物",
                         "换下一档重试" if retry else "确定性失败，不再换档"))
            if not retry:
                chosen = profile
                break
        finally:
            log.detach_attempt()
    else:
        if not reason:
            reason = "全部档位尝试完毕仍失败"

    status = "PASS" if chosen and exit_code == 0 else "FAIL"
    result = {
        "schema": SCHEMA_VERSION,
        "id": row["id"],
        "game_root": str(game_root),
        "game_name": row["app_label"],
        "application_id": row["application_id"],
        "engine_try": profiles,
        "engine_profile": chosen,
        "attempts": attempts,
        "status": status,
        "reason": reason,
        "apk": str(apk) if apk else "",
        "apk_bytes": apk.stat().st_size if apk else 0,
        "sha256": sha,
        "version": "",
        "version_code": None,
        "started_at": started,
        "finished_at": now_stamp(),
        "log": "build.log",
    }
    if apk is not None:
        info = parse_apk_name(apk.name)
        if info:
            result["version"] = info["vname"]
            result["version_code"] = int(info["vcode"])
            result["apk_kind"] = info["kind"]
    write_build_result(out_dir, result)
    log.write("[%s] 结论：%s%s（产物 %s）"
              % (row["id"], status, ("：" + reason) if reason else "", apk or "无"))
    return result


# ------------------------------------------------------------------ 全量流程

def select_rows(rows: list, only: str) -> list:
    if not only.strip():
        return list(rows)
    wanted = [item.strip() for item in only.split(",") if item.strip()]
    by_id = {row["id"]: row for row in rows}
    unknown = [item for item in wanted if item not in by_id]
    if unknown:
        raise SetupError("--only 里有未知 id：%s（清单里有 %s）"
                         % (unknown, sorted(by_id)))
    return [by_id[item] for item in wanted]


def should_skip_resume(row: dict, out_dir: Path) -> tuple:
    """--resume：status=PASS 且 build-result 也是 PASS 且 APK 仍在 ⇒ 跳过。"""
    if not row["status"].upper().startswith("PASS"):
        return False, ""
    result_path = out_dir / row["id"] / "build-result.json"
    if not result_path.is_file():
        return False, "games.tsv 写着 PASS 但没有 build-result.json，重跑"
    try:
        result = json.loads(result_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return False, "build-result.json 读不出来，重跑"
    apk = Path(result.get("apk", ""))
    if result.get("status") != "PASS" or not apk.is_file():
        return False, "产物不在了，重跑"
    return True, "已 PASS 且产物在"


def dry_run(rows: list, repo: Path, base: Path, out_root: Path) -> int:
    """只打印命令与前置检查，绝不执行 gradle/pack、绝不写盘。"""
    problems = 0
    print("== dry-run：只打印将要执行的命令（不编译、不出包、不写盘）==")
    print("仓根：%s" % repo)
    print("游戏根基址：%s" % base)
    print("产物目录：%s" % out_root)
    print("")
    for row in rows:
        game_root = resolve_game_root(base, row["game_root"])
        out_dir = out_root / row["id"]
        profiles = [p.strip() for p in row["engine_try"].split(",") if p.strip()]
        print("-" * 70)
        print("[%s] %s" % (row["id"], game_root))
        if not game_root.is_dir():
            print("  [FAIL] 游戏根不存在")
            problems += 1
            continue
        profile_json = repo / "ports" / row["id"] / "profile.json"
        engine_json = repo / "ports" / row["id"] / "engine.config.json"
        for path in (profile_json, engine_json):
            if not path.is_file():
                print("  [FAIL] 缺 %s" % path)
                problems += 1
        for index, profile in enumerate(profiles, start=1):
            cfg = out_dir / ("engine.config.%s.json" % profile)
            print("  档位 %d/%d：%s  ->  %s" % (index, len(profiles), profile, cfg))
            print("    编译：cmd /c %s --configure-on-demand :tools:erbcc:compileCorpus "
                  "-PeratwEngineProfile=%s -PeratwForeignCorpus=1"
                  % (repo / "Kotera" / "gradlew.bat", profile))
            print("          cwd=%s  ERATW_CORPUS=%s"
                  % (repo / "Kotera", game_root / "ERB"))
            print("    出包：%s" % subprocess.list2cmdline(
                [str(x) for x in pack_command(repo, row, game_root, cfg, out_dir)]))
        print("    日志：%s  /  %s" % (out_dir / "build.log", out_dir / "attempt-*.log"))
    print("-" * 70)
    print("dry-run 结论：%s"
          % ("前置检查全过（命令形状如上）" if problems == 0 else "%d 个前置问题" % problems))
    return 0 if problems == 0 else 2


def doctor(repo: Path, rows: list, base: Path) -> int:
    """环境体检：仓布局 / 工具链 / 子模块 / 游戏根 / profiles / 出包脚本可导入性。"""
    checks = []

    def ok(name: str, detail: str = "") -> None:
        checks.append(("PASS", name, detail))

    def warn(name: str, detail: str) -> None:
        checks.append(("WARN", name, detail))

    def bad(name: str, detail: str) -> None:
        checks.append(("FAIL", name, detail))

    if sys.version_info >= (3, 10):
        ok("python", sys.version.split()[0])
    else:
        bad("python", "需要 Python 3.10+，当前 %s" % sys.version.split()[0])

    for rel in ("app/build.gradle.kts", "settings.gradle.kts", "gradlew.bat",
                "devtools/pack_release.py", "devtools/shell_profile.py",
                "devtools/game_versions.py", "Kotera/gradlew.bat",
                "Kotera/tools/erbcc/build.gradle.kts", "batch/games.tsv"):
        path = repo / rel
        if path.exists():
            ok("仓内文件", rel)
        else:
            bad("仓内文件", "缺 %s" % rel)

    if (repo / "Kotera" / "specs" / "engine-profiles.input.yaml").is_file():
        ok("Kotera 子模块", "specs/engine-profiles.input.yaml 在")
    else:
        bad("Kotera 子模块", "缺 specs/engine-profiles.input.yaml：git submodule update --init --recursive")

    try:
        env = resolve_toolchain(os.environ.copy(), RunLog(None))
        ok("JAVA_HOME", env.get("JAVA_HOME", ""))
        sdk = env.get("ANDROID_HOME", "") or env.get("ANDROID_SDK_ROOT", "")
        ok("ANDROID_HOME", sdk)
        try:
            proc = subprocess.run([str(Path(env["JAVA_HOME"]) / "bin" / "java.exe"), "-version"],
                                  capture_output=True, text=True, timeout=30)
            first = (proc.stderr or proc.stdout or "").strip().splitlines()
            ok("java -version", first[0] if first else "exit %d" % proc.returncode)
        except (OSError, subprocess.SubprocessError) as exc:
            bad("java -version", str(exc))
    except SetupError as exc:
        bad("工具链", str(exc))

    try:
        import yaml  # noqa: F401
        ok("PyYAML", "已安装（devtools/pack_release.py 依赖）")
    except ImportError:
        bad("PyYAML", "缺 PyYAML：pip install pyyaml（devtools 出包链依赖）")

    missing_roots = []
    for row in rows:
        game_root = resolve_game_root(base, row["game_root"])
        if not game_root.is_dir():
            missing_roots.append("%s -> %s" % (row["id"], game_root))
    if missing_roots:
        bad("游戏根", "%d 个不存在：%s" % (len(missing_roots), missing_roots))
    else:
        ok("游戏根", "%d 款全部在 %s 下" % (len(rows), base))

    profile_problems = []
    if str(repo / "devtools") not in sys.path:
        sys.path.insert(0, str(repo / "devtools"))
    try:
        import shell_profile  # noqa: F401 同仓 devtools：壳层配置单源
        for row in rows:
            path = repo / "ports" / row["id"] / "profile.json"
            if not path.is_file():
                profile_problems.append("缺 %s" % path)
                continue
            try:
                shell_profile.validate_profile(
                    json.loads(path.read_text(encoding="utf-8")), source=str(path))
            except (shell_profile.ShellProfileError, json.JSONDecodeError) as exc:
                profile_problems.append("%s：%s" % (path.name, exc))
        for row in rows:
            path = repo / "ports" / row["id"] / "engine.config.json"
            if not path.is_file():
                profile_problems.append("缺 %s" % path)
                continue
            try:
                raw = json.loads(path.read_text(encoding="utf-8"))
            except json.JSONDecodeError as exc:
                profile_problems.append("%s：坏 JSON（%s）" % (path, exc))
                continue
            if raw.get("schema") != 1 or raw.get("engine") is None or raw.get("version") is None:
                profile_problems.append("%s：schema/engine/version 不合法" % path)
                continue
            if raw not in ENGINE_PROFILES.values():
                profile_problems.append("%s：engine+version 不在受支持组合内" % path)
        if profile_problems:
            bad("ports profiles", "；".join(profile_problems))
        else:
            ok("ports profiles", "%d 款 profile.json + engine.config.json 全部合法" % len(rows))
    except ImportError as exc:
        bad("ports profiles", "导入 devtools/shell_profile 失败：%s" % exc)

    out_root = repo / DEFAULT_OUT_DIR_NAME
    try:
        usage = shutil.disk_usage(str(out_root if out_root.exists() else repo))
        free_gib = usage.free / 1024 ** 3
        if free_gib >= 20:
            ok("磁盘余量", "%.1f GiB（out/ 所在盘）" % free_gib)
        else:
            warn("磁盘余量", "只有 %.1f GiB：每款完整包数百 MiB，批量出包会很紧" % free_gib)
    except OSError as exc:
        warn("磁盘余量", "读不出来：%s" % exc)

    # 出包脚本可导入性：本条是本仓结构（app 仓 + Kotera 子模块）最容易踩的坑。
    try:
        with SpecsBridge(repo, RunLog(None)):
            proc = subprocess.run(
                [sys.executable, str(repo / "devtools" / "pack_release.py"), "--help"],
                cwd=str(repo), capture_output=True, text=True, encoding="utf-8",
                errors="replace", timeout=180)
        if proc.returncode == 0:
            ok("pack_release.py 可导入", "python devtools/pack_release.py --help 退出 0")
        else:
            tail = (proc.stderr or proc.stdout or "").strip().splitlines()[-6:]
            bad("pack_release.py 可导入", "退出 %d：%s" % (proc.returncode, " | ".join(tail)))
    except (SetupError, OSError, subprocess.SubprocessError) as exc:
        bad("pack_release.py 可导入", str(exc))

    print("== 环境体检 ==")
    for level, name, detail in checks:
        print("  [%s] %s%s" % (level, name, ("：" + detail) if detail else ""))
    failures = sum(1 for level, _n, _d in checks if level == "FAIL")
    warnings = sum(1 for level, _n, _d in checks if level == "WARN")
    print("")
    if failures:
        print("结论：NOT READY（%d 个 FAIL）" % failures)
        return 2
    print("结论：READY（%d 个 WARN）" % warnings)
    return 0


class _NullBridge:
    """--no-specs-bridge 时的空上下文（仓里已人工放好 specs/ 的用法）。"""

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        description="批量出包驱动：读 batch/games.tsv，逐游戏编语料 + 出 APK（纯标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("--games-file", default="", metavar="PATH",
                        help="游戏清单（缺省 <repo>/batch/games.tsv）")
    parser.add_argument("--out-dir", default="", metavar="DIR",
                        help="产物根目录（缺省 <repo>/out）")
    parser.add_argument("--game-root-base", default=DEFAULT_GAME_ROOT_BASE, metavar="DIR",
                        help="游戏根基址：games.tsv 里的相对路径按它解析（缺省 %s）"
                             % DEFAULT_GAME_ROOT_BASE)
    parser.add_argument("--only", default="", metavar="ID1,ID2",
                        help="只处理这些 id（逗号分隔；按给定顺序）")
    parser.add_argument("--resume", action="store_true",
                        help="断点续跑：跳过 games.tsv 里已 PASS 且产物仍在的游戏")
    parser.add_argument("--dry-run", action="store_true",
                        help="只打印每款的编译/出包命令与前置检查，不执行任何构建、不写盘")
    parser.add_argument("--doctor", action="store_true",
                        help="只做环境体检（仓布局/工具链/子模块/游戏根/profiles/出包脚本可导入性）")
    parser.add_argument("--repo-root", default="", metavar="DIR",
                        help="仓根覆盖（缺省取本脚本的上级目录）")
    parser.add_argument("--no-specs-bridge", action="store_true",
                        help="不建临时 specs/ 桥（仓里已人工放好 specs/ 时用）")
    args = parser.parse_args(argv)

    repo = Path(args.repo_root).resolve() if args.repo_root else repo_root()
    games_file = Path(args.games_file).resolve() if args.games_file else repo / "batch" / "games.tsv"
    out_root = Path(args.out_dir).resolve() if args.out_dir else repo / DEFAULT_OUT_DIR_NAME
    base = Path(args.game_root_base)

    try:
        rows = read_games(games_file)
        selected = select_rows(rows, args.only)
    except SetupError as exc:
        print("[build_all] %s" % exc, file=sys.stderr)
        return 2

    if args.doctor:
        return doctor(repo, selected, base)
    if args.dry_run:
        return dry_run(selected, repo, base, out_root)

    log_root = repo / "batch" / "logs"
    started = time.time()
    print("[build_all] 仓根 %s" % repo)
    print("[build_all] 游戏 %d 款%s；产物根 %s"
          % (len(selected), "（--resume 生效）" if args.resume else "", out_root))
    print("[build_all] 提示：出包期间不要同机并行其它 Gradle 构建（会互相拖慢数倍）。")

    results = []
    setup_error = ""
    try:
        base_env = resolve_toolchain(os.environ.copy(), RunLog(None))
        bridge = ((lambda: SpecsBridge(repo, RunLog(None))) if not args.no_specs_bridge
                  else (lambda: _NullBridge()))
        with bridge():
            for row in selected:
                game_root = resolve_game_root(base, row["game_root"])
                out_dir = out_root / row["id"]
                if args.resume:
                    skip, why = should_skip_resume(row, out_root)
                    if skip:
                        print("\n[%s] --resume 跳过（%s）" % (row["id"], why))
                        continue
                log = RunLog(out_dir / "build.log")
                result = None
                try:
                    log.section("[build_all] %s  开始 %s" % (row["id"], now_stamp()))
                    log.write("[build_all] 游戏根 %s" % game_root)
                    log.write("[build_all] 档位顺序 %s" % row["engine_try"])
                    result = build_one(repo, row, game_root, out_dir, base_env, log)
                except KeyboardInterrupt:
                    raise
                except SetupError as exc:
                    result = {
                        "schema": SCHEMA_VERSION, "id": row["id"], "status": "FAIL",
                        "reason": "环境问题：%s" % exc, "apk": "", "sha256": "",
                        "engine_profile": "", "attempts": [], "finished_at": now_stamp(),
                    }
                    out_dir.mkdir(parents=True, exist_ok=True)
                    write_build_result(out_dir, result)
                    log.write("[%s] 环境问题，判 FAIL：%s" % (row["id"], exc))
                except Exception as exc:  # 单款异常不中断批量
                    result = {
                        "schema": SCHEMA_VERSION, "id": row["id"], "status": "FAIL",
                        "reason": "未预期异常：%s" % exc, "apk": "", "sha256": "",
                        "engine_profile": "", "attempts": [], "finished_at": now_stamp(),
                    }
                    out_dir.mkdir(parents=True, exist_ok=True)
                    write_build_result(out_dir, result)
                    log.write("[%s] 未预期异常，判 FAIL：%r" % (row["id"], exc))
                finally:
                    log.close()
                if (out_dir / "build.log").is_file():
                    log_root.mkdir(parents=True, exist_ok=True)
                    try:
                        shutil.copy2(out_dir / "build.log", log_root / ("%s.log" % row["id"]))
                    except OSError:
                        pass
                row["status"] = result.get("status", "FAIL")
                row["notes"] = note_run(row["notes"], row["status"],
                                        result.get("engine_profile", ""),
                                        result.get("reason", ""))
                write_games(games_file, rows)
                results.append(result)
                print("[build_all] %s → %s" % (row["id"], row["status"]))
    except SetupError as exc:
        setup_error = str(exc)
        print("[build_all] 环境不满足，终止：%s" % exc, file=sys.stderr)
    except KeyboardInterrupt:
        print("\n[build_all] 被中断（Ctrl-C）；已完成的游戏已回写 games.tsv。", file=sys.stderr)
        setup_error = "interrupted"

    # 汇总 + 清单
    if results:
        try:
            sys.path.insert(0, str(repo / "batch"))
            import manifest  # noqa: F401 同目录：out/*/ -> MANIFEST.tsv
            manifest.generate(out_root, games_file)
            print("[build_all] 已刷新 %s" % (out_root / "MANIFEST.tsv"))
        except Exception as exc:  # 清单失败不影响已出的包
            print("[build_all] 警告：生成 MANIFEST.tsv 失败：%s" % exc, file=sys.stderr)
        print("\n== 批量结果 ==")
        for result in results:
            print("  %-16s %-4s %-18s %s"
                  % (result.get("id", "?"), result.get("status", "?"),
                     result.get("engine_profile", "") or "-",
                     result.get("reason", "") or ""))
        passed = sum(1 for r in results if r.get("status") == "PASS")
        failed = [r for r in results if r.get("status") != "PASS"]
        print("[build_all] PASS %d / FAIL %d，用时 %.0f s"
              % (passed, len(failed), time.time() - started))
    if setup_error:
        return 2 if setup_error != "interrupted" else 130
    if results and any(r.get("status") != "PASS" for r in results):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
