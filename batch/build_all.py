#!/usr/bin/env python3
"""批量出包驱动：读 batch/games.tsv，逐游戏按固定流水线「兼容处理 -> 编语料 -> 出 APK -> 验证」。

一条命令把 C:/game 下的十几款 era 游戏批量出成安卓包::

    python batch/build_all.py                     # 全量（按 games.tsv 顺序，串行）
    python batch/build_all.py --only eraav,rorona # 只出几款
    python batch/build_all.py --resume            # 断点续跑：跳过已 PASS 的
    python batch/build_all.py --dry-run           # 只打印流水线每一步与实际命令
    python batch/build_all.py --doctor            # 环境体检（不编译、不出包）
    python batch/build_all.py --require-smoke-harness   # verify 段：缺 lane-24 冒烟工具即判红

每款游戏走同一条固定流水线（契约 §3；兼容差异全部来自 ports/<id>/compat.yaml，脚本里
没有按游戏 id 的分支）::

    1) stage    镜像原语料到 build/compat-staging/<id>/（junction + 硬链接；原语料只读）
    2) erb      compat/erb/*.ERB 覆盖/追加进镜像的 ERB/
    3) patches  按 compat.yaml 顺序应用 compat/patches/*.patch（fuzz=0，失败即停）
    4) compile  :tools:erbcc:compileCorpus（allowlist 在册 => compat 档 + degraded 留痕）
    5) pack     devtools/pack_release.py 第三方通道（--foreign-corpus --offline ...）
    6) verify   sha/bytes/aapt2/zip 由 pack 体检兜底；vmdbg 冒烟 = 预留钩子
                （devtools/verify_apk_smoke.py，lane-24 实现；缺工具默认记 unavailable 不红，
                加 --require-smoke-harness 才 fail-closed）

前 3 段只在 port 真有 payload（erb 补层/补丁）时执行（payload-gated staging，lead
2026-12-01 裁定）：无 payload 的 port 直接拿原语料根编译/出包，路径与命令跟改造前逐字
一致，10 个既有 PASS 包零回归。缺 compat.yaml 的 port 走 batch/compat_model.py 的默认空
manifest（旧布局 compat/*.ERB 仍兼容但打 warning）。

引擎档：compat.yaml 的 engine.try 优先，缺省沿用 games.tsv 的 engine_try；编译失败/出包
失败按顺序换下一档重来（每档日志分开写）；补丁/补层失败属确定性失败，不换档。

落账：out/<id>/build-result.json（含源语料哈希/补丁/补层/降级/verify 段）、
out/<id>/build.log、out/<id>/compat.txt（有兼容 payload 时）、out/MANIFEST.tsv，并回写
games.tsv 的 status/notes。失败不中断；断点续跑看 games.tsv 的 status。

本脚本只做编排；compat.yaml 的解析/应用在 batch/compat_model.py（PyYAML 只在真的解析
compat.yaml 时才需要），独立校验器是 batch/validate_port.py。出包期间不要同机并行其它
Gradle 构建（1 GiB 资源链与全量编译会互相拖到十几分钟）。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import compat_model as cm  # noqa: E402  同目录：兼容声明（compat.yaml）唯一语义层

SCHEMA_VERSION = 1

TSV_COLUMNS = cm.TSV_COLUMNS
TSV_HEADER = cm.TSV_HEADER

# 引擎档位投影 / compat 目录名都只有一份真源（batch/compat_model.py）；这里保留别名，
# 让既有调用点与日志文案不用改。
ENGINE_PROFILES = cm.ENGINE_PROFILES
DEFAULT_TRY_ORDER = cm.DEFAULT_TRY_ORDER
PARSE_ALLOWLIST_NAME = cm.PARSE_ALLOWLIST_NAME
COMPAT_DIR_NAME = cm.COMPAT_DIR_NAME
COMPAT_STAGING_DIR_NAME = cm.COMPAT_STAGING_DIR_NAME
COMPAT_RECORD_NAME = cm.COMPAT_RECORD_NAME

DEFAULT_GAME_ROOT_BASE = r"C:\game"
DEFAULT_OUT_DIR_NAME = "out"
MAX_NOTES_CHARS = 600

# 通用文件工具也收在 compat_model（指纹/删除/哈希只留一份实现）。
sha256_file = cm.sha256_file
_rmtree = cm.remove_tree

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
    try:
        return cm.engine_config_for(profile)
    except cm.CompatError as exc:
        raise SetupError(str(exc))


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


# ------------------------------------------------------------------ 兼容声明（compat.yaml）

def load_manifest(repo: Path, game_id: str, log: RunLog | None = None) -> cm.PortManifest:
    """读 ports/<id>/compat.yaml（缺文件 = 默认空 manifest，向后兼容）；warning 逐条上屏。

    legacy 默认 manifest 的 warning（旧目录布局、缺 compat.yaml 的目录扫描等）不是错误：
    它们只说明这个 port 还没迁到契约目标态，构建行为与该 port 迁移前一致。
    """
    manifest = cm.load_port_manifest(repo, game_id)
    if log is not None:
        for warning in manifest.warnings:
            log.write("[compat] WARN %s" % warning)
    return manifest


def allowlist_entries(path: Path | None) -> list:
    """降级切片清单条目（口径收在 compat_model：去 BOM、跳注释、反斜杠归一）。"""
    return cm.allowlist_entries(path)


def write_compat_record(repo: Path, manifest: cm.PortManifest, game_root: Path,
                        build_root: Path, out_dir: Path, log: RunLog,
                        allowlist: Path | None, applied_patches: list,
                        digest: cm.CorpusDigest | None) -> Path:
    """out/<id>/compat.txt：补层 / 补丁 / 降级切片 / 原语料哈希的构建侧留痕（契约 §3.7）。

    真源仍是随包 assets/erbc.v1/manifest.txt（degraded-slices 段）与 build-result.json；
    本文件是给人看、给报告引用的投影，不参与任何闸门判定。
    """
    degraded = allowlist_entries(allowlist)
    if digest is not None:
        hash_line = ("# 原语料哈希（ERB 树）：sha256 %s / %d 文件 / %d 字节"
                     % (digest.sha256, digest.files, digest.bytes))
    else:
        hash_line = "# 原语料哈希：未采样"
    lines = [
        "# compat 补层 / 补丁 / 降级切片清单（batch/build_all.py 生成；只进构建期副本，原语料未改）",
        "# 生成时间：%s" % now_stamp(),
        "# 原语料根：%s" % game_root,
        hash_line,
        "# 兼容声明：%s" % (
            manifest.manifest_path.relative_to(repo).as_posix() if manifest.manifest_path
            else "缺 compat.yaml => 默认空 manifest（向后兼容）"),
        "# 镜像根（ERATW_GAMEDIR / ERATW_CORPUS 父目录）：%s" % build_root,
        "# 补层文件：%d 个" % len(manifest.erb.names),
        "# 文件名\t来源\t字节\tsha256 前 12 位",
    ]
    for name, source in zip(manifest.erb.names, manifest.erb.sources):
        rel = source.relative_to(repo).as_posix()
        lines.append("%s\t%s\t%d\t%s"
                     % (name, rel, source.stat().st_size, sha256_file(source)[:12]))
    lines.append("#")
    lines.append("# 补丁：%d 个（fuzz=0，只改 compat.yaml 声明的 files）" % len(applied_patches))
    lines.append("# 文件名\tsha256 前 12 位\tscope\t触碰语料文件")
    for patch in applied_patches:
        lines.append("%s\t%s\t%s\t%s"
                     % (patch["name"], patch["sha256"][:12], patch["scope"],
                        ",".join(patch["files"])))
    lines.append("#")
    lines.append("# 降级切片（erbcc 兼容档 THROW 桩）：%d 条" % len(degraded))
    if allowlist is not None:
        lines.append("# 容错清单：%s" % allowlist.relative_to(repo).as_posix())
        lines.append("# 原版同拒依据：原版 Emuera IdentifierDictionary.cs:389-394 "
                     "（CheckUserPrivateVarName 对 SystemInstrument/SystemMethod 冲突判错误行）")
        lines.append("# degraded 文件:行号（= 随包 manifest.txt degraded-slices 段的条数来源）")
        for entry in degraded:
            lines.append("degraded %s" % entry)
    path = out_dir / COMPAT_RECORD_NAME
    tmp = out_dir / (COMPAT_RECORD_NAME + ".tmp-%d" % os.getpid())
    tmp.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    os.replace(tmp, path)
    log.write("[compat] 合并/补丁/降级清单 %s（补层 %d / 补丁 %d / degraded %d）"
              % (path, len(manifest.erb.names), len(applied_patches), len(degraded)))
    return path


# ------------------------------------------------------------------ 固定流水线（契约 §3）

@dataclass
class Stage:
    """流水线的一段：dry-run 只打印 notes/commands，真跑调 run()。

    两边消费同一个对象 => 打印出来的命令就是真跑的那条，不会漂移。
    """

    key: str
    title: str
    notes: list = field(default_factory=list)
    commands: list = field(default_factory=list)  # 每条 = list[str]（未拼成一行）
    skipped: str = ""
    run: object = None


class PortPipeline:
    """每 port 一条固定流水线：stage -> erb overlay -> patches -> compile -> pack -> verify。

    - 前 3 段（语料处理）只在 port 有 payload（erb 补层或补丁）时执行；无 payload 直接拿
      原语料根进 compile/pack（payload-gated staging，lead 2026-12-01 裁定：10 包零回归）。
    - 前 3 段每 port 只跑一次（补丁与档位无关，失败即停，不换档重试）；compile/pack/verify
      是每档一次的尝试段。
    - 兼容差异全部来自 manifest（compat.yaml 数据），这里没有任何按游戏 id 的分支。
    """

    def __init__(self, repo: Path, row: dict, game_root: Path, out_dir: Path, env: dict,
                 log: RunLog, manifest: cm.PortManifest, allowlist: Path | None,
                 config: dict | None = None, fat_apk: bool = False) -> None:
        self.repo = repo
        self.row = row
        self.game_root = game_root
        self.out_dir = out_dir
        self.env = env
        self.log = log
        self.manifest = manifest
        self.allowlist = allowlist
        self.config = dict(config or {})
        # PERF-PACK-SPEED R3：大块素材后置追加（-PeratwFatApk + pack_release --fat-apk）。
        self.fat_apk = fat_apk
        self.erbc_dir = repo / "Kotera" / "tools" / "erbcc" / "build" / "erbc-out"
        # 镜像根是确定性路径（dry-run 与真跑同一个），无 payload 时就是原语料根。
        self.build_root = (cm.staging_root(repo, manifest.id) if manifest.has_payload
                           else game_root)
        self.staging = None
        self.digest_before: cm.CorpusDigest | None = None
        self.digest_after: cm.CorpusDigest | None = None
        self.applied_patches: list = []
        self.compile_exit: int | None = None
        self.pack_exit: int | None = None
        self.pack_tail: list = []
        self.apk = None
        self.sha = ""
        self.verify: dict = {}
        self.stage_log: list = []

    # ---- 语料指纹（invariant 5：原语料前后哈希不变）
    def sample_pristine(self) -> None:
        corpus_root = self.game_root / "ERB"
        if corpus_root.is_dir():
            self.digest_before = cm.corpus_digest(corpus_root)
        if not self.manifest.has_payload:
            # 无 payload = 没有任何写路径，前 3 段全跳过；后哈希直接等于前哈希。
            self.digest_after = self.digest_before

    def sample_digest_after(self) -> None:
        corpus_root = self.game_root / "ERB"
        if corpus_root.is_dir():
            self.digest_after = cm.corpus_digest(corpus_root)

    # ---- plan：前 3 段（每 port 一次）
    def plan_port_stages(self) -> list:
        payload = self.manifest.has_payload
        stage_notes = []
        if payload:
            stage_notes.append("镜像 %s -> %s（junction + 硬链接；原语料只读）"
                               % (self.game_root, self.build_root))
        else:
            stage_notes.append("语料根原样使用 %s（不镜像）" % self.game_root)
        return [
            Stage(key="stage", title="1/6 stage：语料镜像",
                  notes=stage_notes,
                  skipped="" if payload else "无兼容 payload（无 erb 补层/补丁）",
                  run=self._run_stage),
            Stage(key="erb", title="2/6 erb overlay：补层",
                  notes=(["erb: [%s]" % ", ".join(self.manifest.erb.names)]
                         if self.manifest.erb.names else []),
                  skipped="" if self.manifest.erb.names else "compat.erb 为空（无补层）",
                  run=self._run_erb),
            Stage(key="patches", title="3/6 patches：语料补丁",
                  notes=["%s（scope=%s，files=%s）"
                         % (spec.name, spec.scope, ",".join(spec.files))
                         for spec in self.manifest.patches],
                  skipped="" if self.manifest.patches else "compat.patches 为空（无补丁）",
                  run=self._run_patches),
        ]

    # ---- plan：后 3 段（每档一次）
    def plan_attempt_stages(self, profile: str, index: int, total: int,
                            profile_cfg: Path) -> list:
        compile_cmd = compile_command(self.repo, profile, self.allowlist)
        pack_cmd = self._pack_argv(profile_cfg)
        verify_notes = []
        verify_commands = []
        script = cm.verifier_script(self.repo)
        if script is not None:
            verify_notes.append("vmdbg 冒烟（lane-24 统一验证接口）：%s" % script)
            verify_notes.append(
                "以出包后的真实 APK 路径替换占位 <APK>；证据落 %s"
                % (self.out_dir / "verify-smoke.json"))
            verify_commands.append([
                sys.executable, str(script), "--apk", "<APK>",
                "--json-out", str(self.out_dir / "verify-smoke.json")])
        else:
            verify_notes.append(
                "vmdbg 冒烟 = 预留钩子：缺 %s（lane-24 未落地）"
                % cm.VERIFIER_SCRIPT_REL.as_posix())
            verify_notes.append(
                "smoke=%s => 记 unavailable 不阻断%s"
                % (self.manifest.verification.smoke,
                   "（--require-smoke-harness 时判红）"
                   if self.config.get("require_smoke_harness") else ""))
        return [
            Stage(key="compile",
                  title="4/6 compile：编语料（档位 %d/%d %s）" % (index, total, profile),
                  notes=["ERATW_CORPUS=%s  ERATW_GAMEDIR=%s"
                         % (self.build_root / "ERB", self.build_root)],
                  commands=[compile_cmd],
                  run=lambda: self._run_compile(profile)),
            Stage(key="pack", title="5/6 pack：出 APK（档位 %s）" % profile,
                  notes=[],
                  commands=[pack_cmd],
                  run=lambda: self._run_pack(profile_cfg)),
            Stage(key="verify", title="6/6 verify：出包体检 + vmdbg 冒烟",
                  notes=verify_notes,
                  commands=verify_commands,
                  run=self._run_verify),
        ]

    # ---- 执行
    def execute(self, stages: list) -> tuple:
        for stage in stages:
            if stage.skipped:
                self.stage_log.append(
                    {"key": stage.key, "status": "skipped", "detail": stage.skipped})
                self.log.write("[%s] %s —— 跳过：%s"
                               % (self.row["id"], stage.title, stage.skipped))
                continue
            self.log.write("[%s] %s" % (self.row["id"], stage.title))
            for note in stage.notes:
                self.log.write("  " + note)
            try:
                ok, detail = stage.run() if stage.run is not None else (True, "")
            except (cm.CompatError, SetupError, OSError) as exc:
                self.stage_log.append(
                    {"key": stage.key, "status": "fail", "detail": str(exc)})
                return False, "%s 失败：%s" % (stage.title, exc)
            self.stage_log.append(
                {"key": stage.key, "status": "pass" if ok else "fail", "detail": detail})
            if detail:
                self.log.write("  " + detail)
            if not ok:
                return False, detail or ("%s 失败" % stage.title)
        return True, ""

    # ---- 语料处理三段
    def _run_stage(self) -> tuple:
        self.staging = cm.stage_corpus(self.repo, self.manifest, self.game_root, self.log.write)
        self.build_root = self.staging
        return True, "镜像根 %s" % self.staging

    def _run_erb(self) -> tuple:
        if self.staging is None:
            raise cm.CompatError("erb overlay 缺 stage 镜像（流水线顺序错）")
        overlaid = cm.overlay_erb(self.manifest, self.staging, self.log.write)
        return True, "补层 %d 个文件 -> %s/ERB" % (len(overlaid), self.staging)

    def _run_patches(self) -> tuple:
        if self.staging is None:
            raise cm.CompatError("patches 缺 stage 镜像（流水线顺序错）")
        applied = []
        for spec in self.manifest.patches:
            try:
                rels = cm.apply_patch_to_tree(self.staging / "ERB", spec.path, self.log.write)
            except cm.PatchError as exc:
                return False, ("补丁 %s 应用失败（fuzz 必须 0，失败即停）：%s"
                               % (spec.name, exc))
            applied.append({"name": spec.name, "sha256": sha256_file(spec.path),
                            "scope": spec.scope, "files": list(rels)})
        self.applied_patches = applied
        corpus_root = self.game_root / "ERB"
        if corpus_root.is_dir():
            self.digest_after = cm.corpus_digest(corpus_root)
            if (self.digest_before is not None
                    and self.digest_after.sha256 != self.digest_before.sha256):
                return False, ("原语料在应用补丁后哈希改变（%s -> %s）：补丁写到了原语料"
                               "而不是构建期副本"
                               % (self.digest_before.sha256[:12],
                                  self.digest_after.sha256[:12]))
        return True, "已应用补丁 %d 个" % len(applied)

    # ---- 每档三段
    def _run_compile(self, profile: str) -> tuple:
        compile_exit, program, _tail = compile_corpus(
            self.repo, profile, self.build_root, self.erbc_dir, self.env, self.log,
            self.allowlist)
        self.compile_exit = compile_exit
        if compile_exit != 0 or program is None:
            return False, "语料编译失败（exit %s）" % compile_exit
        return True, "program.erbc %s（%s）" % (program, human_bytes(program.stat().st_size))

    def _run_pack(self, profile_cfg: Path) -> tuple:
        copy_engine_report(self.repo, self.log)
        pack_exit, pack_tail = run_pack(self.repo, self.row, self.build_root, profile_cfg,
                                        self.out_dir, self.erbc_dir, self.env, self.log,
                                        self.allowlist is not None, self.fat_apk)
        self.pack_exit = pack_exit
        self.pack_tail = pack_tail
        if pack_exit != 0:
            _retry, fail_reason = classify_pack_failure(pack_exit, pack_tail)
            return False, fail_reason
        return True, "出包 exit 0"

    def _run_verify(self) -> tuple:
        """verify 段：收 APK（沿用既有 harvest 口径）+ vmdbg 冒烟（预留钩子）。

        - 冒烟器存在：跑它，证据落 out/<id>/verify-smoke.json；required 且失败 = fail-closed。
        - 冒烟器不存在（lane-24 未落地）：记 verify.status=unavailable **不阻断**；
          只有显式 --require-smoke-harness 才按 required fail-closed 判红（lead 2026-12-01
          裁定：无证据=WARN、有证据且失败=FAIL）。
        """
        self.apk, self.sha = harvest_apk(self.repo, self.out_dir, self.log,
                                         allow_gradle_copy=False)
        required = self.manifest.verification.smoke == "required"
        script = cm.verifier_script(self.repo)
        if script is None:
            self.verify = {"status": "unavailable", "required": required,
                           "detail": "缺 %s（lane-24 预留钩子未落地）"
                                     % cm.VERIFIER_SCRIPT_REL.as_posix()}
            if required and self.config.get("require_smoke_harness"):
                return False, ("冒烟不可执行：smoke=required 且 --require-smoke-harness 开启，"
                               "缺 %s" % cm.VERIFIER_SCRIPT_REL.as_posix())
            self.log.write("[verify] WARN 预留钩子未落地（smoke=%s）=> 记 unavailable，不阻断"
                           % self.manifest.verification.smoke)
            return True, "verify: unavailable（预留钩子）"
        if self.apk is None:
            self.verify = {"status": "unavailable", "required": required,
                           "detail": "无 APK 可冒烟"}
            return (False if required else True), "verify: 无 APK 可冒烟"
        json_out = self.out_dir / "verify-smoke.json"
        command = [sys.executable, str(script), "--apk", str(self.apk),
                   "--json-out", str(json_out)]
        code, _tail = run_streaming(command, self.repo, self.env, self.log)
        if code == 2:
            # 契约 §4：exit 2 = 用法/环境错误（APK 打不开、vmdbg 未构建、Java 缺失），
            # 不是包的问题 => 记 unavailable（与「冒烟器未落地」同档），不按 fail-closed 判红。
            self.verify = {"status": "unavailable", "required": required, "exit": code,
                           "json": str(json_out),
                           "detail": "冒烟器退出 2（环境/用法错误，不是包缺陷）"}
            if required and self.config.get("require_smoke_harness"):
                return False, ("冒烟不可执行（exit 2 环境错误）且 --require-smoke-harness 开启；见 %s"
                               % json_out)
            self.log.write("[verify] WARN 冒烟器退出 2（环境/用法错误，不是包缺陷）=> 记 unavailable")
            return True, "verify: unavailable（环境错误 exit 2）"
        self.verify = {"status": "pass" if code == 0 else "fail", "required": required,
                       "exit": code, "json": str(json_out)}
        if code != 0:
            if required:
                return False, ("vmdbg 冒烟失败（exit %d，smoke=required fail-closed；见 %s）"
                               % (code, json_out))
            self.log.write("[verify] 警告：冒烟失败（exit %d）但 smoke=optional，不阻断" % code)
            return True, "verify: 冒烟失败（optional）"
        return True, "verify: 冒烟 pass（%s）" % json_out

    def _pack_argv(self, profile_cfg: Path) -> list:
        return pack_command(self.repo, self.row, self.build_root, profile_cfg,
                            self.out_dir, self.allowlist is not None,
                            getattr(self, "fat_apk", False))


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


def compile_command(repo: Path, profile: str, allowlist: Path | None = None) -> list:
    """compileCorpus 的命令行（只此一份：dry-run 打印与真跑共用同一条）。"""
    gradlew = repo / "Kotera" / "gradlew.bat"
    if not gradlew.is_file():
        raise SetupError("缺 Kotera gradle wrapper：%s" % gradlew)
    cmd = [
        "cmd", "/c", str(gradlew),
        "--configure-on-demand",
        ":tools:erbcc:compileCorpus",
        # 2026-12-03 全局修复：同一 worktree 多次不同 profile 编译时，gradle 会从旧的
        # inputs 快照恢复 task 结果（实测 em_ee 参数下 engine-report 仍是 snake）。
        # 强制重跑该任务，确保 -PeratwEngineProfile 真进入编译。
        "--rerun-tasks",
        "-PeratwEngineProfile=%s" % profile,
        # 第三方语料根不是 eraTW 补丁表的根：显式声明，编译面整表不适用
        # （与 pack --foreign-corpus 同义，避免 eraTW 补丁目标缺席被判红）。
        "-PeratwForeignCorpus=1",
    ]
    if allowlist is not None:
        # 绝对路径：gradle 侧按仓根解析相对路径，这里直接钉死，避免 CWD 口径漂移。
        cmd += [
            "-PcompileMode=compat",
            "-PallowParseFailures=%s" % Path(allowlist).resolve(),
        ]
    return cmd


def corpus_env(env: dict, build_root: Path) -> dict:
    """语料/游戏根同源环境（ERATW_CORPUS 是 ERATW_GAMEDIR 的 ERB 子目录）。"""
    run_env = dict(env)
    run_env["ERATW_CORPUS"] = str(build_root / "ERB")
    run_env["ERATW_GAMEDIR"] = str(build_root)
    return run_env


def compile_corpus(repo: Path, profile: str, build_root: Path, erbc_dir: Path,
                   env: dict, log: RunLog, allowlist: Path | None = None) -> tuple:
    """跑 :tools:erbcc:compileCorpus；返回 (exit_code, erbc program 路径或 None, tail)。

    [allowlist] 非空 => 该款走 **兼容档**（-PcompileMode=compat -PallowParseFailures=<清单>）：
    清单内的失败切片降级为入口 THROW 桩随包，清单外的任何失败照旧拒落盘。为 None 时
    命令行与改动前逐字一致（严格档），其它 port 零变化。
    """
    cmd = compile_command(repo, profile, allowlist)
    code, tail = run_streaming(cmd, repo / "Kotera", corpus_env(env, build_root), log)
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
                 out_dir: Path, allow_degraded: bool = False,
                 fat_apk: bool = False) -> list:
    cmd = [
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
    if allow_degraded:
        # 兼容档产物随包带 degraded-slices 段；pack_release 默认拒出包，必须显式放行
        # （见 pack_release.report_degraded_corpus）。
        cmd.append("--allow-degraded-corpus")
    if fat_apk:
        # PERF-PACK-SPEED R3：AGP 只打小件，大块素材由 :app:fatApk 后置追加并重签；
        # pack_release 随之改读 app-release-fat.apk 并给 gradle 传 -PeratwFatApk=1。
        cmd.append("--fat-apk")
    return cmd


def safe_rmtree(path: Path) -> None:
    """删目录时只摘链接、绝不递归进链接。

    `-PeratwFatApk` 的 `generated/gameAssetsBig` 里放的是**指向共享语料的目录 junction**；
    `shutil.rmtree` 会顺着 junction 把语料本体删光。这里先自顶向下摘掉 junction / symlink，
    再对剩下的实体目录做正常 rmtree。
    """
    if not path.exists():
        return
    for root, dirs, _files in os.walk(path, topdown=True):
        for name in list(dirs):
            sub = Path(root) / name
            try:
                is_junction = os.path.isjunction(sub)
            except (AttributeError, OSError):
                is_junction = False
            if is_junction or sub.is_symlink():
                try:
                    os.rmdir(sub) if is_junction else os.unlink(sub)
                except OSError:
                    pass
                dirs.remove(name)
    shutil.rmtree(path, ignore_errors=False)


def clean_stale_assets(repo: Path, log: RunLog) -> list:
    """清掉上一款/上一档遗留的「随包语料资产」中间产物。

    为什么需要：`pack_release.py` 走 `:app:assembleRelease`，而上游 AGP 的
    `mergeReleaseAssets` 会把 `app/build/generated/gameAssets` 里的**旧游戏资产**一起合并；
    连续出包（尤其换游戏/换档重试）时同一路径被登记两次，构建直接判红：

        Execution failed for task ':app:mergeReleaseAssets'.
        > [CSV/Cstr.csv] ...: Error: Duplicate resources

    这不是语料问题、也不是档位问题，是构建目录串味（2026-12-01 Wave2 的 eraAWT 首次踩到，
    手工清 `generated/gameAssets` + `intermediates/assets` 后 v24 一次过）。批量连跑必须
    自动清，否则第 2 款起就开始随机失败、还会被误判成「引擎档不兼容」。

    @return 被删除的目录列表（仅用于日志留痕；不存在的目录跳过）。
    """
    targets = [
        repo / "app" / "build" / "generated" / "gameAssets",
        # -PeratwFatApk 的大块素材根：里面是**指向语料的目录 junction**，
        # 必须按 junction 安全删（递归进去 = 删共享根语料，AGENTS 第 1 节）。
        repo / "app" / "build" / "generated" / "gameAssetsBig",
        repo / "app" / "build" / "intermediates" / "assets",
        repo / "app" / "build" / "intermediates" / "merged_assets",
    ]
    removed = []
    for path in targets:
        if not path.exists():
            continue
        try:
            safe_rmtree(path)
            removed.append(path)
        except OSError as exc:  # 删不掉不阻断：让构建自己判红，日志留证
            log.write("[clean] 清残留失败 %s：%s（继续）" % (path, exc))
    if removed:
        log.write("[clean] 清残留资产目录 %d 个：%s"
                  % (len(removed), ", ".join(str(p.relative_to(repo)) for p in removed)))
    return removed


def run_pack(repo: Path, game_row: dict, game_root: Path, profile_cfg: Path,
             out_dir: Path, erbc_dir: Path, env: dict, log: RunLog,
             allow_degraded: bool = False, fat_apk: bool = False) -> tuple:
    clean_stale_assets(repo, log)
    cmd = pack_command(repo, game_row, game_root, profile_cfg, out_dir, allow_degraded, fat_apk)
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


def _base_result(repo: Path, row: dict, game_root: Path, started: str,
                 manifest: cm.PortManifest | None, pipeline: PortPipeline | None,
                 profiles: list, degraded: list) -> dict:
    """build-result.json 的公共段（既有字段一个不改，只增兼容/哈希/流水线留痕字段）。"""
    digest = pipeline.digest_before if pipeline is not None else None
    after = pipeline.digest_after if pipeline is not None else None
    unchanged = bool(digest and after and digest.sha256 == after.sha256)
    return {
        "schema": SCHEMA_VERSION,
        "id": row["id"],
        "game_root": str(game_root),
        "game_name": row["app_label"],
        "application_id": row["application_id"],
        "engine_try": list(profiles),
        "engine_profile": "",
        "compat_manifest": (manifest.manifest_path.relative_to(repo).as_posix()
                            if manifest is not None and manifest.manifest_path
                            else ""),
        "compat_payload": bool(manifest.has_payload) if manifest is not None else False,
        "compat_files": ([Path(name).name for name in manifest.erb.names]
                         if manifest is not None else []),
        "patches": list(pipeline.applied_patches) if pipeline is not None else [],
        "parse_allowlist": (manifest.allowlist.path.relative_to(repo).as_posix()
                            if manifest is not None and manifest.allowlist.path else ""),
        "degraded_slices": len(degraded),
        "source_corpus_sha256": digest.sha256 if digest else "",
        "source_corpus_files": digest.files if digest else 0,
        "source_corpus_bytes": digest.bytes if digest else 0,
        "source_corpus_sha256_after_pack": after.sha256 if after else "",
        "source_corpus_unchanged": unchanged,
        "verify": dict(pipeline.verify) if pipeline is not None else {},
        "pipeline": list(pipeline.stage_log) if pipeline is not None else [],
        "attempts": [],
        "status": "FAIL",
        "reason": "",
        "apk": "",
        "apk_bytes": 0,
        "sha256": "",
        "version": "",
        "version_code": None,
        "started_at": started,
        "finished_at": now_stamp(),
        "log": "build.log",
    }


def _fail_early(repo: Path, row: dict, game_root: Path, out_dir: Path, log: RunLog,
                started: str, reason: str) -> dict:
    """声明/前置级失败也要落 build-result.json（此处还没有 manifest/pipeline 可写）。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    result = _base_result(repo, row, game_root, started, None, None,
                          [p.strip() for p in row["engine_try"].split(",") if p.strip()], [])
    result["reason"] = reason
    write_build_result(out_dir, result)
    log.write("[%s] %s，判 FAIL" % (row["id"], reason))
    return result


def build_one(repo: Path, row: dict, game_root: Path, out_dir: Path, env: dict,
              log: RunLog, config: dict | None = None) -> dict:
    """跑一款游戏的固定流水线；返回结果 dict（同时写 build.log / build-result.json）。"""
    config = dict(config or {})
    out_dir.mkdir(parents=True, exist_ok=True)
    started = now_stamp()
    games_try = [p.strip() for p in row["engine_try"].split(",") if p.strip()]
    # 兼容声明是唯一差异源：解析/结构不合法 = 该 port 的确定性失败（不猜着继续跑）。
    try:
        manifest = load_manifest(repo, row["id"], log)
    except cm.CompatError as exc:
        return _fail_early(repo, row, game_root, out_dir, log, started,
                           "compat.yaml 不合法：%s" % exc)
    problems = cm.check_manifest_structure(manifest, repo)
    if problems:
        return _fail_early(repo, row, game_root, out_dir, log, started,
                           "compat 声明结构不合法：%s" % "；".join(problems))
    try:
        profiles = cm.resolve_try_profiles(manifest, games_try)
    except cm.CompatError as exc:
        return _fail_early(repo, row, game_root, out_dir, log, started, str(exc))
    allowlist = manifest.allowlist.path
    degraded = allowlist_entries(allowlist)
    log.write("[compat] 兼容声明：%s"
              % (manifest.manifest_path.relative_to(repo).as_posix()
                 if manifest.manifest_path else "缺 compat.yaml => 默认空 manifest（向后兼容）"))
    log.write("[compat] 补层 %d / 补丁 %d / allowlist %s / smoke=%s"
              % (len(manifest.erb.names), len(manifest.patches),
                 allowlist.relative_to(repo).as_posix() if allowlist else "<strict>",
                 manifest.verification.smoke))
    if allowlist is not None:
        log.write("[allowlist] 兼容档：%s 在册 %d 条 => compileCorpus "
                  "-PcompileMode=compat -PallowParseFailures；出包追加 --allow-degraded-corpus"
                  % (allowlist, len(degraded)))
    pipeline = PortPipeline(repo, row, game_root, out_dir, env, log, manifest, allowlist,
                            config, fat_apk=bool(config.get('fat_apk')))
    pipeline.sample_pristine()
    payload = manifest.has_payload or allowlist is not None
    # 前 3 段（stage -> erb -> patches）每 port 只跑一次：补丁/补层与档位无关，失败即停。
    ok, reason = pipeline.execute(pipeline.plan_port_stages())
    if pipeline.digest_after is None:
        pipeline.sample_digest_after()
    if payload and ok:
        write_compat_record(repo, manifest, game_root, pipeline.build_root, out_dir, log,
                            allowlist, pipeline.applied_patches, pipeline.digest_before)
    if not ok:
        result = _base_result(repo, row, game_root, started, manifest, pipeline, profiles,
                              degraded)
        result["reason"] = reason
        write_build_result(out_dir, result)
        log.write("[%s] 结论：FAIL（语料处理阶段失败）：%s" % (row["id"], reason))
        return result
    attempts = []
    chosen = ""
    exit_code = None
    apk = None
    sha = ""
    reason = ""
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
            clear_stale_artifacts(repo, pipeline.erbc_dir, out_dir, log)
            profile_cfg = write_engine_config(
                out_dir / ("engine.config.%s.json" % profile), profile)
            log.write("[config] 引擎配置 %s：%s"
                      % (profile_cfg, json.dumps(ENGINE_PROFILES[profile], ensure_ascii=False)))
            ok, reason = pipeline.execute(
                pipeline.plan_attempt_stages(profile, index, len(profiles), profile_cfg))
            attempt["compile_exit"] = pipeline.compile_exit
            attempt["pack_exit"] = pipeline.pack_exit
            attempt["verify"] = dict(pipeline.verify)
            exit_code = pipeline.pack_exit
            if ok:
                attempt["status"] = "PASS"
                attempt["reason"] = ""
                chosen = profile
                reason = ""
                apk, sha = pipeline.apk, pipeline.sha
                log.write("[%s] 档位 %s 出包成功：%s（%s）"
                          % (row["id"], profile, apk,
                             human_bytes(apk.stat().st_size) if apk else "无产物"))
                break
            if pipeline.compile_exit not in (0, None):
                attempt["status"] = "COMPILE_FAIL"
                attempt["reason"] = reason
                log.write("[%s] %s，换下一档" % (row["id"], reason))
                continue
            if pipeline.verify.get("status") == "fail":
                # 冒烟失败与档位无关：verify 段已按 required fail-closed 判定，不再换档。
                attempt["status"] = "VERIFY_FAIL"
                attempt["reason"] = reason
                chosen = profile
                apk, sha = pipeline.apk, pipeline.sha
                log.write("[%s] %s（确定性失败，不再换档）" % (row["id"], reason))
                break
            retry, fail_reason = classify_pack_failure(pipeline.pack_exit or 1,
                                                       pipeline.pack_tail)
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
    result = _base_result(repo, row, game_root, started, manifest, pipeline, profiles, degraded)
    result.update({
        "attempts": attempts,
        "status": status,
        "reason": reason,
        "engine_profile": chosen,
        "apk": str(apk) if apk else "",
        "apk_bytes": apk.stat().st_size if apk else 0,
        "sha256": sha,
    })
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


def print_dry_stages(stages: list, indent: str = "  ") -> None:
    """把一段流水线打成可读文本（dry-run 专用；命令就是真跑会用的那条）。"""
    for stage in stages:
        if stage.skipped:
            print("%s%s —— 跳过：%s" % (indent, stage.title, stage.skipped))
            continue
        print("%s%s" % (indent, stage.title))
        for note in stage.notes:
            print("%s  - %s" % (indent, note))
        for command in stage.commands:
            print("%s  [cmd] %s"
                  % (indent, subprocess.list2cmdline([str(x) for x in command])))


def dry_run(rows: list, repo: Path, base: Path, out_root: Path) -> int:
    """只打印固定流水线每一步与实际命令，绝不执行 gradle/pack、绝不写盘。"""
    problems = 0
    print("== dry-run：固定流水线 stage -> erb -> patches -> compile -> pack -> verify ==")
    print("仓根：%s" % repo)
    print("游戏根基址：%s" % base)
    print("产物目录：%s" % out_root)
    print("")
    for row in rows:
        game_root = resolve_game_root(base, row["game_root"])
        out_dir = out_root / row["id"]
        print("-" * 70)
        print("[%s] %s" % (row["id"], game_root))
        if not game_root.is_dir():
            print("  [FAIL] 游戏根不存在")
            problems += 1
            continue
        for path in (repo / "ports" / row["id"] / "profile.json",
                     repo / "ports" / row["id"] / "engine.config.json"):
            if not path.is_file():
                print("  [FAIL] 缺 %s" % path)
                problems += 1
        try:
            manifest = cm.load_port_manifest(repo, row["id"])
        except cm.CompatError as exc:
            print("  [FAIL] compat.yaml：%s" % exc)
            problems += 1
            continue
        if manifest.manifest_path is not None:
            print("  兼容声明：%s（schema %d）"
                  % (manifest.manifest_path.relative_to(repo).as_posix(), manifest.schema))
        else:
            print("  兼容声明：缺 compat.yaml => 默认空 manifest（向后兼容）")
        games_try = [p.strip() for p in row["engine_try"].split(",") if p.strip()]
        try:
            profiles = cm.resolve_try_profiles(manifest, games_try)
        except cm.CompatError as exc:
            print("  [FAIL] %s" % exc)
            problems += 1
            continue
        print("  引擎档：profile=%s；尝试顺序=%s"
              % (manifest.engine.profile or "<未声明>", ", ".join(profiles)))
        print("  erb: [%s]" % ", ".join(manifest.erb.names))
        print("  补丁: [%s]" % ", ".join(spec.name for spec in manifest.patches))
        print("  allowlist：%s；smoke=%s"
              % (manifest.allowlist.file or "<strict>", manifest.verification.smoke))
        for warning in manifest.warnings:
            print("    [WARN] %s" % warning)
        for problem in cm.check_manifest_structure(manifest, repo):
            print("  [FAIL] %s" % problem)
            problems += 1
        pipeline = PortPipeline(repo, row, game_root, out_dir, {}, RunLog(None),
                                manifest, manifest.allowlist.path, {})
        if manifest.has_payload:
            print("  镜像根：%s（原语料不动）" % pipeline.build_root)
        else:
            print("  语料根：%s（无 payload，原样使用）" % pipeline.build_root)
        print_dry_stages(pipeline.plan_port_stages())
        for index, profile in enumerate(profiles, start=1):
            cfg = out_dir / ("engine.config.%s.json" % profile)
            print("  --- 档位 %d/%d：%s -> %s" % (index, len(profiles), profile, cfg))
            print_dry_stages(
                pipeline.plan_attempt_stages(profile, index, len(profiles), cfg),
                indent="    ")
        print("  日志：%s  /  %s" % (out_dir / "build.log", out_dir / "attempt-*.log"))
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

    # 兼容声明（compat.yaml schema v1）：用与出包相同的解析器体检，避免 dry-run 才发现红。
    manifest_problems = []
    manifest_warnings = []
    for row in rows:
        try:
            manifest = cm.load_port_manifest(repo, row["id"])
        except cm.CompatError as exc:
            manifest_problems.append("%s: %s" % (row["id"], exc))
            continue
        manifest_problems.extend("%s: %s" % (row["id"], problem)
                                 for problem in cm.check_manifest_structure(manifest, repo))
        manifest_warnings.extend("%s: %s" % (row["id"], warning)
                                 for warning in manifest.warnings)
    declared = 0
    for row in rows:
        path = repo / "ports" / row["id"] / cm.COMPAT_YAML_NAME
        if path.is_file():
            declared += 1
    if manifest_problems:
        bad("compat 声明", "；".join(manifest_problems))
    elif manifest_warnings:
        warn("compat 声明", "%d/%d 款有 compat.yaml；%d 条 WARN（首条：%s）"
             % (declared, len(rows), len(manifest_warnings), manifest_warnings[0]))
    else:
        ok("compat 声明", "%d/%d 款有 compat.yaml，声明全部合法" % (declared, len(rows)))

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
                        help="只打印固定流水线每一步与实际命令（stage/erb/patches/compile/pack/"
                             "verify），不执行任何构建、不写盘")
    parser.add_argument("--doctor", action="store_true",
                        help="只做环境体检（仓布局/工具链/子模块/游戏根/profiles/出包脚本可导入性）")
    parser.add_argument("--repo-root", default="", metavar="DIR",
                        help="仓根覆盖（缺省取本脚本的上级目录）")
    parser.add_argument("--no-specs-bridge", action="store_true",
                        help="不建临时 specs/ 桥（仓里已人工放好 specs/ 时用）")
    parser.add_argument("--fat-apk", action="store_true",
                        help="PERF-PACK-SPEED R3：大块素材（resources/sound/bad）改由 :app:fatApk "
                             "后置追加进薄 APK（AGP 只打小件），产物取 app-release-fat.apk")
    parser.add_argument("--require-smoke-harness", action="store_true",
                        help="verify 段 fail-closed：smoke=required 且缺 "
                             "devtools/verify_apk_smoke.py 时判红（默认缺工具只记 unavailable）")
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
                    result = build_one(
                        repo, row, game_root, out_dir, base_env, log,
                        {"require_smoke_harness": args.require_smoke_harness,
                         "fat_apk": args.fat_apk})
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
