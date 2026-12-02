#!/usr/bin/env python3
r"""EraPorter 每游戏兼容声明（ports/<id>/compat.yaml，schema v1）的唯一语义层。

本模块是 B3 兼容架构（C:/DSH/compat-series/research/COMPAT-ARCH-CONTRACT.md）的 Python 侧
单源：**解析 / 校验 / 应用**三件事都只在这里实现，batch/build_all.py 与 batch/validate_port.py
都消费它，不再各自散落一份口径。

契约要点（照抄 §0/§1/§2/§3，代码里的判据都指得到这几条）：

- 三层分离：引擎层（Kotera）/ 语料缺陷层（本模块的声明式 staging 补丁）/ 原生扩展层
  （compat/erb 纯 ERB）。游戏差异只允许是 ports/<id>/ 下的数据，**禁止按游戏 id 写分支**。
- 原语料字节不变：补丁/补层只作用于构建期镜像副本（build/compat-staging/<id>/），
  原语料只读；前后哈希由 corpus_digest() 交验。
- 端口目录（目标态）::

      ports/<id>/
        profile.json            # 应用身份（保持现状）
        engine.config.json      # 引擎档声明（保持现状；权威印章在 out/ 的 build-result/APK）
        compat.yaml             # 唯一兼容声明（本模块 schema v1）
        compat/erb/*.ERB        # 增量补层（旧布局 compat/*.ERB 仍兼容，但打 warning）
        compat/patches/*.patch  # 语料补丁，unified diff，fuzz 必须 0
        parse-allowlist.tsv     # 降级切片（保留；由 compat.yaml.allowlist.file 引用）

- 缺 compat.yaml 的 port 走**默认空 manifest**（向后兼容，零新增义务）：补层按旧目录扫描、
  容错清单按旧文件名探测、冒烟 optional；这才是 10 个既有 PASS 包不回归的前提。

补丁口径（写补丁 / 校验补丁都按这个来）::

- 一个 .patch 是标准 unified diff（可带 git 头 diff --git / index / new file mode 行，
  不接受 rename / copy 头 —— 那会让「只改 files 声明」失效）。
- 补丁内路径相对**语料根（<game_root>/ERB）**，可带 a/ b/ 前缀；git 的 C 风格引号路径
  （非 ASCII 文件名被 core.quotepath 转成 \NNN）会被还原。
- compat.yaml 里 patch 的 files 列表是同一口径的相对路径；必须与补丁实际触碰的路径
  逐条相等（多、少、改名都判错）。
- fuzz 必须 0：hunk 只允许落在头里写的行号上，上下文/删除行必须逐字节命中；不搜索偏移。
  校验时另做一次「反向应用必须逐字节还原 pristine」的往返检查，防解析器自欺。
- 行尾字节照抄：补丁 body 行按字节比较（CRLF 语料的补丁必须在 body 里带 CR，见
  devtools/corpus-patches 的既有口径）；只有 ---/+++、@@、diff --git 这些头行会容忍
  尾部 CR。用编辑器整体转成 CRLF 的补丁会在应用时报「fuzz 不为 0」，这是有意的红。

本模块只用 Python 标准库；只有真的解析 compat.yaml 时才 import PyYAML（出包链本就依赖它，
缺了给可操作报错；无 compat.yaml 的 port 完全不碰 yaml）。
"""
from __future__ import annotations

import hashlib
import os
import re
import shutil
import subprocess
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Iterable, Sequence

# ------------------------------------------------------------------ 常量

COMPAT_SCHEMA_VERSION = 1
COMPAT_YAML_NAME = "compat.yaml"
COMPAT_DIR_NAME = "compat"
COMPAT_ERB_DIR_NAME = "erb"
COMPAT_PATCH_DIR_NAME = "patches"
PARSE_ALLOWLIST_NAME = "parse-allowlist.tsv"
ENGINE_CONFIG_NAME = "engine.config.json"
PROFILE_JSON_NAME = "profile.json"
BUILD_RESULT_NAME = "build-result.json"
COMPAT_STAGING_DIR_NAME = "compat-staging"
COMPAT_RECORD_NAME = "compat.txt"

# 出包验证阶段的冒烟证据（契约 §4 的统一验证接口产物）：validate_port 按这个名单找证据。
SMOKE_EVIDENCE_NAMES = (
    "verify-smoke.json",
    "apk-smoke.json",
    "smoke.json",
    "smoke-result.json",
)
VERIFIER_SCRIPT_REL = Path("devtools") / "verify_apk_smoke.py"

PATCH_SCOPES = ("debug", "runtime", "mixed")
SMOKE_MODES = ("required", "optional")
DEFAULT_SMOKE_MODE = "required"

# 游戏清单列（batch/games.tsv）——build_all（读写）与 validate_port（只读）共用同一列定义，
# 避免两处各记一份表头。
TSV_COLUMNS = ("id", "game_root", "app_label", "application_id", "engine_try", "status", "notes")
TSV_HEADER = "\t".join(TSV_COLUMNS)

# 三个引擎档的唯一出处 = Kotera/specs/engine-profiles.input.yaml 的 targets 段
# （profile -> engine + stamp_version）。这里只做「档位 id -> 配置三键」的投影，
# 不另造事实：新增档位要先改 specs，再同步本表（validate_port 会拿 specs 交叉核对）。
ENGINE_PROFILES = {
    "v24_1824": {"schema": 1, "engine": "v24", "version": "1824+v24"},
    "em_ee_1824_v22": {"schema": 1, "engine": "em_ee", "version": "1824+v22+EMv18+EEv57"},
    "snake_4981": {"schema": 1, "engine": "snake", "version": "4.981"},
}
DEFAULT_TRY_ORDER = ("v24_1824", "em_ee_1824_v22", "snake_4981")

ID_RE = re.compile(r"^[a-z][a-z0-9_-]*$")


class CompatError(RuntimeError):
    """compat.yaml 结构/路径不合法（不是「port 有兼容缺陷」，是声明本身坏了）。"""


class PatchError(CompatError):
    """补丁不可应用 / 不满足 fuzz=0 / 越界改动。"""


# ------------------------------------------------------------------ 数据类

@dataclass(frozen=True)
class EngineSpec:
    """engine 段。

    profile: 首选档（契约要求 = 实际出包印章）；缺省空串 = 未声明，沿用 games.tsv 的 engine_try。
    try_profiles: 尝试顺序；空元组 = 未声明，沿用 games.tsv 的 engine_try。
    source: 取值来源（compat.yaml / engine.config.json / 未声明），便于报错定位。
    """

    profile: str = ""
    try_profiles: tuple = ()
    source: str = "default"


@dataclass(frozen=True)
class ErbOverlay:
    """compat/erb 补层：names 是相对 compat/erb/ 的声明名，sources 是解析到的磁盘文件。"""

    names: tuple = ()
    sources: tuple = ()
    legacy: tuple = ()  # 命中的旧布局（compat/<name>）声明名


@dataclass(frozen=True)
class PatchSpec:
    """compat/patches 下的一份语料补丁（声明 + 解析后的磁盘路径）。"""

    name: str = ""
    path: Path | None = None
    reason: str = ""
    anchor: str = ""
    files: tuple = ()
    scope: str = "mixed"
    expected_removed_failures: int | None = None


@dataclass(frozen=True)
class AllowlistSpec:
    """降级切片清单；file 为 None ⇒ strict 档（契约要求 strict 档必须为空）。"""

    file: str | None = None
    path: Path | None = None


@dataclass(frozen=True)
class VerifySpec:
    """出包验证（vmdbg 冒烟）。声明式 manifest 缺省 required，默认空 manifest 缺省 optional。"""

    smoke: str = "optional"


@dataclass(frozen=True)
class PortManifest:
    """一个 port 的完整兼容声明（compat.yaml 解析结果，或向后兼容的默认空 manifest）。"""

    id: str
    schema: int = COMPAT_SCHEMA_VERSION
    manifest_path: Path | None = None
    engine: EngineSpec = field(default_factory=EngineSpec)
    erb: ErbOverlay = field(default_factory=ErbOverlay)
    patches: tuple = ()
    allowlist: AllowlistSpec = field(default_factory=AllowlistSpec)
    verification: VerifySpec = field(default_factory=VerifySpec)
    warnings: tuple = ()
    declared: bool = False

    @property
    def has_payload(self) -> bool:
        """是否有会改写构建期语料副本的内容（= 是否需要 stage 镜像）。"""
        return bool(self.erb.names or self.patches)

    @property
    def try_profiles(self) -> tuple:
        return self.engine.try_profiles


@dataclass(frozen=True)
class GameRow:
    """games.tsv 的一行（validate_port 只读用）。"""

    id: str
    game_root: str
    app_label: str = ""
    application_id: str = ""
    engine_try: tuple = DEFAULT_TRY_ORDER
    status: str = ""
    notes: str = ""


@dataclass(frozen=True)
class CorpusDigest:
    """语料树指纹（供「原语料前后哈希不变」判据用；与 mtime 无关）。"""

    sha256: str
    files: int
    bytes: int

    def as_dict(self) -> dict:
        return {"sha256": self.sha256, "files": self.files, "bytes": self.bytes}


@dataclass(frozen=True)
class PatchPreview:
    """补丁在 pristine 语料上的预演结果（validate_port 不变量 2 的读数）。"""

    ok: bool
    errors: tuple = ()
    touched: tuple = ()
    changes: tuple = ()  # (rel_path, before_bytes|None, after_bytes|None)

    @property
    def changed_files(self) -> tuple:
        return tuple(rel for rel, _before, _after in self.changes)


# ------------------------------------------------------------------ 小工具

def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def now_stamp_name() -> str:
    import time

    return time.strftime("%Y-%m-%dT%H:%M:%S%z")


def remove_tree(path: Path) -> bool:
    """尽力删目录（junction/symlink 只摘链接不追目标）；不存在算成功。"""
    if not path.exists() and not path.is_symlink():
        return True
    checker = getattr(os.path, "isjunction", None)
    if checker is not None:
        try:
            if bool(checker(path)):
                os.rmdir(path)
                return True
        except OSError:
            pass
    if path.is_dir() and not path.is_symlink():
        try:
            shutil.rmtree(path, ignore_errors=False)
            return True
        except FileNotFoundError:
            return True
        except OSError:
            shutil.rmtree(path, ignore_errors=True)
            return not path.exists()
    try:
        path.unlink()
        return True
    except FileNotFoundError:
        return True
    except OSError:
        return False


def is_dir_link(path: Path) -> bool:
    """目录型链接（Windows junction 或 posix symlink-to-dir）。"""
    checker = getattr(os.path, "isjunction", None)
    if checker is not None:
        try:
            if bool(checker(path)):
                return True
        except OSError:
            pass
    try:
        return bool(path.is_symlink()) and path.is_dir()
    except OSError:
        return False


def make_dir_junction(link: Path, target: Path) -> bool:
    """把 link 建成指向 target 的目录链接：Windows 用 mklink /J，其它平台用 symlink。"""
    if os.name != "nt":
        try:
            os.symlink(target, link, target_is_directory=True)
            return link.is_dir()
        except OSError:
            return False
    try:
        proc = subprocess.run(
            ["cmd", "/c", "mklink", "/J", str(link), str(target)],
            capture_output=True, text=True, encoding="utf-8", errors="replace")
    except OSError:
        return False
    return link.is_dir() and proc.returncode == 0


def mirror_entry(link: Path, target: Path, log: Callable[[str], None] | None = None) -> bool:
    """把一个目录/文件以最小代价挂进镜像：目录 = junction，文件 = 硬链接，失败退化复制。

    硬链接只挂链接、不改原 inode；真正要改写某个文件时由 materialize_parent() +
    原子替换先把该路径从链接链上「解绑」，所以原语料永远不被写。
    """
    writer = log or (lambda _msg: None)
    try:
        if target.is_dir():
            if make_dir_junction(link, target):
                return True
            shutil.copytree(target, link)
            return True
        try:
            os.link(target, link)
            return True
        except OSError:
            shutil.copy2(target, link)
            return True
    except OSError as exc:
        writer("[compat] 镜像失败 %s -> %s：%s" % (link, target, exc))
        return False


def materialize_parent(root: Path, parts: Sequence[str],
                       log: Callable[[str], None] | None = None) -> Path:
    """把 root/<parts...> 这条路径上的链接目录换成真目录，返回父目录。

    为什么必须做：staging 的 ERB 子目录是 junction、文件是硬链接；直接往 junction 里写
    新文件会写进**原语料目录**、直接改硬链接会改**原语料 inode**。这里逐级把链接目录
    「解绑」成真目录（原有子项重新以 junction/硬链接挂进来），后续写文件再用
    os.replace 原子换目录项，原语料一个字节都不动。
    """
    writer = log or (lambda _msg: None)
    current = root
    for part in parts:
        nxt = current / part
        if nxt.exists() and is_dir_link(nxt):
            real = Path(os.path.realpath(str(nxt)))
            try:
                children = sorted(real.iterdir(), key=lambda p: p.name.lower())
            except OSError as exc:
                raise PatchError("无法解绑镜像目录 %s（%s）" % (nxt, exc))
            try:
                os.rmdir(nxt) if os.name == "nt" or not nxt.is_symlink() else os.unlink(nxt)
            except OSError as exc:
                raise PatchError("无法解绑镜像目录 %s（%s）" % (nxt, exc))
            nxt.mkdir(parents=True, exist_ok=True)
            for child in children:
                mirror_entry(nxt / child.name, child, writer)
        elif not nxt.exists():
            nxt.mkdir(parents=True, exist_ok=True)
        elif not nxt.is_dir():
            raise PatchError("镜像路径 %s 不是目录（补丁要写进它下面）" % nxt)
        current = nxt
    return current


def write_file_atomically(path: Path, data: bytes) -> None:
    """原子写：先写临时文件再 os.replace。硬链接目标因此只会被换掉目录项，原文件不受影响。"""
    tmp = path.with_name(path.name + ".tmp-compat-%d" % os.getpid())
    try:
        with open(tmp, "wb") as fh:
            fh.write(data)
        os.replace(tmp, path)
    finally:
        try:
            if tmp.exists():
                tmp.unlink()
        except OSError:
            pass


# ------------------------------------------------------------------ 路径口径

def normalize_corpus_rel(value: str, *, field_name: str = "路径") -> str:
    """把补丁/声明里的相对路径归一成 posix 相对路径；越界（绝对/..）直接判错。"""
    text = str(value).strip()
    if not text:
        raise CompatError("%s 为空" % field_name)
    text = text.replace("\\", "/")
    while text.startswith("./"):
        text = text[2:]
    if text.startswith("/") or re.match(r"^[A-Za-z]:", text):
        raise CompatError("%s 必须是相对语料根的路径：%r" % (field_name, value))
    parts = [part for part in text.split("/") if part not in ("", ".")]
    if not parts or any(part == ".." for part in parts):
        raise CompatError("%s 不允许 .. 越界：%r" % (field_name, value))
    return "/".join(parts)


def normalize_erb_name(value: str, *, field_name: str = "compat.erb 文件名") -> str:
    return normalize_corpus_rel(value, field_name=field_name)


def _strip_patch_prefix(path: str) -> str:
    """统一去掉 a/ b/ 前缀（git 的 -p1 口径）。"""
    norm = path.replace("\\", "/")
    for prefix in ("a/", "b/"):
        if norm.startswith(prefix):
            return norm[len(prefix):]
    return norm


def _git_unquote(raw: bytes) -> bytes:
    r"""还原 git 的 C 风格引号路径（非 ASCII 路径被 core.quotepath 转义成 \NNN 八进制）。"""
    if len(raw) < 2 or not raw.startswith(b'"') or not raw.endswith(b'"'):
        return raw
    body = raw[1:-1]
    out = bytearray()
    i = 0
    while i < len(body):
        byte = body[i]
        if byte != 0x5C:  # 不是反斜杠
            out.append(byte)
            i += 1
            continue
        i += 1
        if i >= len(body):
            out.append(0x5C)
            break
        esc = body[i]
        mapping = {0x61: 0x07, 0x62: 0x08, 0x74: 0x09, 0x6E: 0x0A, 0x76: 0x0B,
                   0x66: 0x0C, 0x72: 0x0D, 0x22: 0x22, 0x5C: 0x5C}
        if esc in mapping:
            out.append(mapping[esc])
            i += 1
        elif 0x30 <= esc <= 0x37:
            digits = body[i:i + 3]
            if len(digits) != 3 or not all(0x30 <= d <= 0x37 for d in digits):
                out.append(0x5C)
                continue
            out.append(int(digits.decode("ascii"), 8) & 0xFF)
            i += 3
        else:
            out.append(0x5C)
    return bytes(out)


# ------------------------------------------------------------------ 引擎档

def engine_config_for(profile: str) -> dict:
    cfg = ENGINE_PROFILES.get(profile)
    if cfg is None:
        raise CompatError("未知引擎档：%r（已知 %s）" % (profile, sorted(ENGINE_PROFILES)))
    return dict(cfg)


def profile_of_engine_config(config: dict) -> str:
    """engine.config.json 三键 -> 档位 id；不在表内返回空串（不猜）。"""
    if not isinstance(config, dict):
        return ""
    for profile, cfg in ENGINE_PROFILES.items():
        if config.get("engine") == cfg["engine"] and config.get("version") == cfg["version"]:
            return profile
    return ""


def read_engine_config(port_dir: Path) -> tuple:
    """读 ports/<id>/engine.config.json -> (config, error)。缺失/坏 JSON 不抛，交调用方处置。"""
    import json

    path = port_dir / ENGINE_CONFIG_NAME
    if not path.is_file():
        return {}, "缺 %s" % path
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return {}, "%s 读不出来：%s" % (path, exc)
    if not isinstance(raw, dict):
        return {}, "%s 不是 JSON 对象" % path
    return raw, ""


def read_engine_targets(repo: Path) -> tuple:
    """读 Kotera/specs/engine-profiles.input.yaml 的 targets 段（校验档位表漂移用）。

    返回 (targets_dict, error)；specs 不可读或 PyYAML 缺失都只报错不抛。
    """
    path = repo / "Kotera" / "specs" / "engine-profiles.input.yaml"
    if not path.is_file():
        return {}, "缺 %s" % path
    try:
        import yaml
    except ImportError as exc:  # pragma: no cover - 环境缺依赖
        return {}, "缺 PyYAML（%s）" % exc
    try:
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as exc:
        return {}, "%s 读不出来：%s" % (path, exc)
    targets = data.get("targets") if isinstance(data, dict) else None
    if not isinstance(targets, dict):
        return {}, "%s 没有 targets 段" % path
    return dict(targets), ""


# ------------------------------------------------------------------ games.tsv（只读）

def resolve_game_root(base: Path, value: str) -> Path:
    raw = Path(value.strip())
    return raw if raw.is_absolute() else (base / raw)


def read_games_rows(path: Path) -> tuple:
    """只读解析 games.tsv -> (rows, error)。validate_port 用；build_all 另有带写回校验的实现。"""
    if not path.is_file():
        return [], "找不到游戏清单：%s" % path
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        return [], "读不到游戏清单 %s：%s" % (path, exc)
    lines = [ln for ln in text.splitlines() if ln.strip()]
    if not lines:
        return [], "游戏清单为空：%s" % path
    header = lines[0].split("\t")
    if header != list(TSV_COLUMNS):
        return [], "游戏清单表头不符：期望 %s，实际 %s" % (list(TSV_COLUMNS), header)
    rows = []
    seen = set()
    for lineno, line in enumerate(lines[1:], start=2):
        parts = line.split("\t")
        if len(parts) != len(TSV_COLUMNS):
            return [], "%s:%d 列数 %d != %d" % (path, lineno, len(parts), len(TSV_COLUMNS))
        raw = dict(zip(TSV_COLUMNS, parts))
        if not raw.get("id") or raw["id"] in seen:
            return [], "%s:%d id 为空或重复：%r" % (path, lineno, raw.get("id"))
        seen.add(raw["id"])
        profiles = tuple(p.strip() for p in raw.get("engine_try", "").split(",") if p.strip())
        rows.append(GameRow(
            id=raw["id"],
            game_root=raw["game_root"].strip(),
            app_label=raw.get("app_label", ""),
            application_id=raw.get("application_id", ""),
            engine_try=profiles or DEFAULT_TRY_ORDER,
            status=raw.get("status", ""),
            notes=raw.get("notes", ""),
        ))
    return rows, ""


# ------------------------------------------------------------------ 语料指纹

def corpus_digest(erb_root: Path) -> CorpusDigest:
    """语料树指纹：逐文件 (相对路径, 字节数, 内容 sha256) 排序后总哈希。

    与 mtime/文件顺序无关：同一棵语料的两次读数逐字节相同，用于「原语料前后哈希不变」。
    """
    if not erb_root.is_dir():
        raise CompatError("语料根不存在（或不是目录）：%s" % erb_root)
    entries = []
    total_bytes = 0
    for path in sorted((p for p in erb_root.rglob("*") if p.is_file()),
                       key=lambda p: p.relative_to(erb_root).as_posix()):
        rel = path.relative_to(erb_root).as_posix()
        size = path.stat().st_size
        digest = sha256_file(path)
        entries.append((rel, size, digest))
        total_bytes += size
    payload = hashlib.sha256()
    for rel, size, digest in entries:
        payload.update(("%s\x00%d\x00%s\n" % (rel, size, digest)).encode("utf-8"))
    return CorpusDigest(sha256=payload.hexdigest(), files=len(entries), bytes=total_bytes)


# ------------------------------------------------------------------ unified diff 解析 / 应用

_HUNK_RE = re.compile(rb"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
_NO_NEWLINE = b"\\ No newline at end of file"


@dataclass(frozen=True)
class Hunk:
    old_start: int
    old_count: int
    new_start: int
    new_count: int
    lines: tuple  # ((prefix: bytes, payload: bytes with newline if any), ...)


@dataclass(frozen=True)
class FilePatch:
    old_path: str | None
    new_path: str | None
    hunks: tuple


@dataclass(frozen=True)
class ParsedPatch:
    path: Path | None
    files: tuple

    @property
    def touched(self) -> tuple:
        names = []
        for fp in self.files:
            for name in (fp.old_path, fp.new_path):
                if name and name not in names:
                    names.append(name)
        return tuple(names)


def _patch_header_path(raw: bytes) -> str | None:
    """解析 ----- / +++++ 行里的路径：去时间戳、去引号、去 a/ b/ 前缀；/dev/null -> None。"""
    payload = raw.split(b"\t")[0].strip()
    if not payload:
        return None
    unquoted = _git_unquote(payload)
    if unquoted == b"/dev/null":
        return None
    try:
        text = unquoted.decode("utf-8")
    except UnicodeDecodeError:
        text = unquoted.decode("utf-8", "surrogateescape")
    return normalize_corpus_rel(_strip_patch_prefix(text), field_name="补丁目标路径")


def parse_patch_bytes(data: bytes, source: str = "") -> ParsedPatch:
    """解析 unified diff（不应用）。只认 hunk 语义，rename/copy 头直接判错。"""
    label = source or "<patch>"
    lines = data.split(b"\n")
    if lines and lines[-1] == b"":
        lines.pop()
    files = []
    current = None  # (old_path, new_path, hunks)
    index = 0
    while index < len(lines):
        line = lines[index]
        if line.startswith(b"rename from ") or line.startswith(b"rename to ") \
                or line.startswith(b"copy from ") or line.startswith(b"copy to "):
            raise PatchError("%s：不支持 rename/copy 补丁（会破坏「只改 files 声明」判据）" % label)
        if line.startswith(b"--- "):
            if index + 1 >= len(lines) or not lines[index + 1].startswith(b"+++ "):
                raise PatchError("%s：--- 行后必须紧跟 +++ 行" % label)
            if current is not None and current[2]:
                files.append(current)
            old_path = _patch_header_path(line[4:])
            new_path = _patch_header_path(lines[index + 1][4:])
            if old_path is None and new_path is None:
                raise PatchError("%s：--- / +++ 两侧都是 /dev/null" % label)
            current = (old_path, new_path, [])
            index += 2
            continue
        if line.startswith(b"@@ "):
            if current is None:
                raise PatchError("%s：hunk 出现在 ---/+++ 文件头之前" % label)
            match = _HUNK_RE.match(line)
            if match is None:
                raise PatchError("%s：无法解析 hunk 头 %r" % (label, line[:120]))
            old_start = int(match.group(1))
            old_count = int(match.group(2)) if match.group(2) is not None else 1
            new_start = int(match.group(3))
            new_count = int(match.group(4)) if match.group(4) is not None else 1
            index += 1
            body = []  # [prefix, payload, no_newline]
            while index < len(lines):
                raw = lines[index]
                if raw.startswith(b"@@ ") or raw.startswith(b"diff --git ") \
                        or raw.startswith(b"--- "):
                    break
                if raw.rstrip(b"\r") == _NO_NEWLINE:
                    if not body:
                        raise PatchError("%s：\\ No newline 标记前没有内容行" % label)
                    body[-1] = (body[-1][0], body[-1][1], True)
                    index += 1
                    continue
                prefix = raw[:1]
                if prefix not in (b" ", b"+", b"-"):
                    if raw == b"":
                        raise PatchError("%s：hunk 内出现空行（上下文空行必须写成单个空格）" % label)
                    raise PatchError("%s：非法 hunk 行 %r" % (label, raw[:120]))
                body.append((prefix, raw[1:], False))
                index += 1
            chunks = []
            for prefix, payload, no_newline in body:
                chunks.append((prefix, payload if no_newline else payload + b"\n"))
            old_used = sum(1 for prefix, _p in chunks if prefix in (b" ", b"-"))
            new_used = sum(1 for prefix, _p in chunks if prefix in (b" ", b"+"))
            if old_used != old_count or new_used != new_count:
                raise PatchError(
                    "%s：hunk @@ -%d,%d +%d,%d @@ 行数与内容不符（实际 -%d +%d）"
                    % (label, old_start, old_count, new_start, new_count, old_used, new_used))
            current[2].append(Hunk(old_start, old_count, new_start, new_count, tuple(chunks)))
            continue
        index += 1
    if current is not None and current[2]:
        files.append(current)
    if not files:
        raise PatchError("%s：没有解析到任何 file/hunk" % label)
    parsed = []
    for old_path, new_path, hunks in files:
        if not hunks:
            raise PatchError("%s：%s 没有 hunk" % (label, new_path or old_path))
        if old_path and new_path and old_path != new_path:
            raise PatchError("%s：不支持路径改名 %r -> %r" % (label, old_path, new_path))
        parsed.append(FilePatch(old_path=old_path, new_path=new_path, hunks=tuple(hunks)))
    return ParsedPatch(path=None, files=tuple(parsed))


def _apply_hunks(chunks: list, hunks: Sequence[Hunk], *, reverse: bool) -> list:
    """把 hunks 作用到 chunks（含行尾字节的 chunk 列表）；fuzz=0 = 行号必须逐字对上。"""
    match_prefixes = (b" ", b"+") if reverse else (b" ", b"-")
    emit_prefixes = (b" ", b"-") if reverse else (b" ", b"+")
    out = []
    cursor = 0
    for hunk in hunks:
        old_count = hunk.new_count if reverse else hunk.old_count
        new_count = hunk.old_count if reverse else hunk.new_count
        start_line = hunk.new_start if reverse else hunk.old_start
        position = start_line - 1 if old_count > 0 else start_line
        if position < cursor:
            raise PatchError("hunk 位置乱序/重叠（-%d +%d）" % (hunk.old_start, hunk.new_start))
        out.extend(chunks[cursor:position])
        cursor = position
        matched = 0
        emitted = 0
        for prefix, payload in hunk.lines:
            if prefix in match_prefixes:
                if cursor >= len(chunks):
                    raise PatchError("hunk 超出文件末尾（fuzz 不为 0）：期望 %r" % payload[:120])
                if chunks[cursor] != payload:
                    raise PatchError(
                        "hunk 第 %d 行不匹配（fuzz 不为 0）：期望 %r 实际 %r"
                        % (cursor + 1, payload[:120], chunks[cursor][:120]))
                if prefix in emit_prefixes:
                    out.append(payload)
                    emitted += 1
                cursor += 1
                matched += 1
            elif prefix in emit_prefixes:
                out.append(payload)
                emitted += 1
            else:  # pragma: no cover - 解析阶段已挡住
                raise PatchError("非法 hunk 行前缀：%r" % prefix)
        if matched != old_count or emitted != new_count:
            raise PatchError("hunk 行数与头不符（实际 -%d +%d）" % (matched, emitted))
    out.extend(chunks[cursor:])
    return out


def apply_file_patch(original: bytes | None, file_patch: FilePatch, *,
                     reverse: bool = False) -> bytes:
    """应用（或反向应用）单个文件的 hunks；original=None 表示新建文件。"""
    chunks = [] if original is None else original.splitlines(keepends=True)
    if original is None and not reverse:
        expected_old = file_patch.old_path
        if expected_old is not None:
            raise PatchError("补丁声明改文件 %r，但目标文件不存在" % expected_old)
    result_chunks = _apply_hunks(chunks, file_patch.hunks, reverse=reverse)
    result = b"".join(result_chunks)
    if not reverse and file_patch.new_path is None and result != b"":
        raise PatchError("删除补丁 %r 应用后文件非空（末行缺换行/解析错）" % file_patch.old_path)
    return result


def verify_patch_on_pristine(corpus_root: Path, patch_path: Path,
                             declared_files: Sequence[str]) -> PatchPreview:
    """在 pristine 语料上预演一份补丁：fuzz=0、只改声明文件、反向可逐字节还原。"""
    errors = []
    try:
        declared = [normalize_corpus_rel(str(name), field_name="compat.patches.files")
                    for name in declared_files]
    except CompatError as exc:
        return PatchPreview(ok=False, errors=(str(exc),))
    try:
        data = patch_path.read_bytes()
    except OSError as exc:
        return PatchPreview(ok=False, errors=("读不到补丁 %s：%s" % (patch_path, exc),))
    try:
        parsed = parse_patch_bytes(data, source=patch_path.name)
    except PatchError as exc:
        return PatchPreview(ok=False, errors=(str(exc),))
    touched = parsed.touched
    missing = [name for name in declared if name not in touched]
    extra = [name for name in touched if name not in declared]
    if missing:
        errors.append("声明了但补丁没碰的文件：%s" % missing)
    if extra:
        errors.append("补丁碰了但没声明的文件：%s" % extra)
    if len(declared) != len(set(declared)):
        errors.append("files 声明里有重复项")
    changes = []
    for file_patch in parsed.files:
        rel = file_patch.new_path or file_patch.old_path
        target = corpus_root / rel
        try:
            if file_patch.old_path is None:
                if target.exists():
                    errors.append("新建补丁 %r 的目标在 pristine 语料里已存在" % rel)
                    continue
                before = None
            else:
                if not target.is_file():
                    errors.append("补丁改的 %r 不在 pristine 语料里" % rel)
                    continue
                before = target.read_bytes()
            after = apply_file_patch(before, file_patch)
            restored = apply_file_patch(after, file_patch, reverse=True)
            if restored != (before if before is not None else b""):
                errors.append("%r 反向应用无法逐字节还原 pristine（解析/应用不自洽）" % rel)
            if before is not None and after == before:
                errors.append("%r 补丁对该文件没有实际改动（可能已应用过）" % rel)
            changes.append((rel, before, after))
        except (PatchError, OSError) as exc:
            errors.append("%r：%s" % (rel, exc))
    return PatchPreview(ok=not errors, errors=tuple(errors), touched=touched,
                        changes=tuple(changes))


def apply_patch_to_tree(corpus_root: Path, patch_path: Path,
                        log: Callable[[str], None] | None = None) -> tuple:
    """把一份补丁应用到构建期镜像（corpus_root = staging 的 ERB/）；不改原语料。"""
    writer = log or (lambda _msg: None)
    data = patch_path.read_bytes()
    parsed = parse_patch_bytes(data, source=patch_path.name)
    applied = []
    for file_patch in parsed.files:
        rel = file_patch.new_path or file_patch.old_path
        assert rel is not None
        target = corpus_root / rel
        original = target.read_bytes() if target.is_file() else None
        result = apply_file_patch(original, file_patch)
        parent_parts = rel.split("/")[:-1]
        if parent_parts:
            materialize_parent(corpus_root, parent_parts, writer)
        if file_patch.new_path is None:
            if target.exists():
                target.unlink()
        else:
            write_file_atomically(target, result)
        applied.append(rel)
    writer("[patch] 已应用 %s（%d 个文件）" % (patch_path.name, len(applied)))
    return tuple(applied)


# ------------------------------------------------------------------ 构建期镜像（stage / overlay）

def staging_root(repo: Path, port_id: str) -> Path:
    return repo / "build" / COMPAT_STAGING_DIR_NAME / port_id


def stage_corpus(repo: Path, manifest: PortManifest, game_root: Path,
                 log: Callable[[str], None] | None = None) -> Path:
    """stage 段：把游戏根镜像到 build/compat-staging/<id>/（junction + 硬链接，原语料只读）。

    返回镜像根；调用方把它同时当 ERATW_GAMEDIR 与「ERATW_CORPUS 的父目录」用，
    pack_release 的「语料/数据同源」闸因此仍然成立。
    """
    writer = log or (lambda _msg: None)
    if not game_root.is_dir():
        raise CompatError("游戏根不存在（或不是目录）：%s" % game_root)
    erb_root = game_root / "ERB"
    if not erb_root.is_dir():
        raise CompatError("游戏根缺 ERB/ 语料目录：%s" % erb_root)
    staging = staging_root(repo, manifest.id)
    remove_tree(staging)
    staging.mkdir(parents=True, exist_ok=True)
    for entry in sorted(game_root.iterdir(), key=lambda p: p.name.lower()):
        if entry.name.lower() == "erb":
            continue
        mirror_entry(staging / entry.name, entry, writer)
    erb_mirror = staging / "ERB"
    erb_mirror.mkdir(parents=True, exist_ok=True)
    for entry in sorted(erb_root.iterdir(), key=lambda p: p.name.lower()):
        mirror_entry(erb_mirror / entry.name, entry, writer)
    writer("[compat] 构建期语料副本 %s（镜像 %s，原语料只读）" % (erb_mirror, game_root))
    return staging


def overlay_erb(manifest: PortManifest, staging: Path,
                log: Callable[[str], None] | None = None) -> tuple:
    """erb overlay 段：把 compat/erb 声明的补层文件覆盖/追加到镜像的 ERB/。"""
    writer = log or (lambda _msg: None)
    erb_mirror = staging / "ERB"
    if not erb_mirror.is_dir():
        raise CompatError("镜像缺 ERB/：%s" % erb_mirror)
    overlaid = []
    for name, source in zip(manifest.erb.names, manifest.erb.sources):
        rel = normalize_erb_name(name)
        target = erb_mirror / rel
        parent_parts = rel.split("/")[:-1]
        if parent_parts:
            materialize_parent(erb_mirror, parent_parts, writer)
        if target.exists() or target.is_symlink():
            writer("[compat] 补层覆盖语料同名项：%s" % rel)
            try:
                if target.is_dir() and not is_dir_link(target):
                    raise CompatError("补层 %r 与语料同名目录冲突（补层只能是文件）" % rel)
                target.unlink()
            except OSError as exc:
                raise CompatError("补层覆盖 %s 失败：%s" % (target, exc))
        shutil.copy2(source, target)
        overlaid.append(rel)
    writer("[compat] 补层 %d 个文件 → %s" % (len(overlaid), erb_mirror))
    return tuple(overlaid)


# ------------------------------------------------------------------ compat.yaml 解析

def _yaml_module(source: str):
    try:
        import yaml
    except ImportError as exc:  # pragma: no cover - 环境缺依赖
        raise CompatError(
            "解析 %s 需要 PyYAML（pip install pyyaml；devtools 出包链本就依赖它）：%s"
            % (source, exc))
    return yaml


def _load_yaml_dict(text: str, source: str) -> dict:
    yaml = _yaml_module(source)
    try:
        data = yaml.safe_load(text)
    except yaml.YAMLError as exc:
        raise CompatError("%s 不是合法 YAML：%s" % (source, exc))
    if data is None:
        return {}
    if not isinstance(data, dict):
        raise CompatError("%s 顶层必须是映射（mapping）" % source)
    return data


def _check_keys(data: dict, allowed: Sequence[str], where: str, warnings: list) -> None:
    for key in data:
        if key not in allowed:
            warnings.append("%s：未知键 %r（忽略；契约 v1 无此键，拼写检查一下）" % (where, key))


def _expect_str(value, where: str, *, allow_empty: bool = False) -> str:
    if not isinstance(value, str):
        raise CompatError("%s 必须是字符串，实际 %r" % (where, value))
    text = value.strip()
    if not text and not allow_empty:
        raise CompatError("%s 不能为空" % where)
    return text


def _expect_str_list(value, where: str) -> list:
    if value is None:
        return []
    if isinstance(value, str):
        raise CompatError("%s 必须是列表（单个值也要写成 [x]）" % where)
    if not isinstance(value, list):
        raise CompatError("%s 必须是列表，实际 %r" % (where, value))
    return [_expect_str(item, "%s[%d]" % (where, index))
            for index, item in enumerate(value)]


def _expect_int(value, where: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise CompatError("%s 必须是整数，实际 %r" % (where, value))
    return value


def _expect_dict(value, where: str) -> dict:
    if value is None:
        return {}
    if not isinstance(value, dict):
        raise CompatError("%s 必须是映射（mapping），实际 %r" % (where, value))
    return value


def _resolve_erb_sources(port_dir: Path, names: Sequence[str],
                         warnings: list) -> tuple:
    """把声明的补层名解析成磁盘文件：优先 compat/erb/<name>，回落旧布局 compat/<name>（warn）。"""
    files = []
    sources = []
    legacy = []
    for raw_name in names:
        name = normalize_erb_name(raw_name)
        candidate = port_dir / COMPAT_DIR_NAME / COMPAT_ERB_DIR_NAME / name
        if candidate.is_file():
            files.append(name)
            sources.append(candidate)
            continue
        legacy_candidate = port_dir / COMPAT_DIR_NAME / name
        if legacy_candidate.is_file():
            warnings.append(
                "compat.erb 的 %r 命中旧目录布局 ports/%s/compat/%s（契约目标是 "
                "compat/erb/）；迁移完成后请挪文件并删旧副本"
                % (name, port_dir.name, name))
            files.append(name)
            sources.append(legacy_candidate)
            legacy.append(name)
            continue
        raise CompatError(
            "compat.erb 声明的 %r 不存在：先找 %s，再回落 %s"
            % (name, candidate, legacy_candidate))
    return tuple(files), tuple(sources), tuple(legacy)


def _scan_stray_erb(port_dir: Path, declared: Sequence[str], warnings: list) -> None:
    """声明式 manifest 下，compat/erb 与 compat/ 里未被声明的 .ERB 只告警、不参与合并。"""
    declared_set = set(declared)
    erb_dir = port_dir / COMPAT_DIR_NAME / COMPAT_ERB_DIR_NAME
    if erb_dir.is_dir():
        for path in sorted(erb_dir.iterdir(), key=lambda p: p.name.lower()):
            if path.is_file() and path.suffix.lower() == ".erb" and path.name not in declared_set:
                warnings.append("compat/erb 下的 %r 未被 compat.yaml 声明，不参与合并" % path.name)
    legacy_dir = port_dir / COMPAT_DIR_NAME
    if legacy_dir.is_dir():
        for path in sorted(legacy_dir.iterdir(), key=lambda p: p.name.lower()):
            if path.is_file() and path.suffix.lower() == ".erb":
                warnings.append(
                    "旧目录布局 ports/%s/compat/%s 存在：契约目标位置是 compat/erb/，"
                    "该文件未声明则不参与合并，请迁移" % (port_dir.name, path.name))


def _parse_patches(port_dir: Path, raw_patches, warnings: list) -> tuple:
    if raw_patches is None:
        return ()
    if not isinstance(raw_patches, list):
        raise CompatError("compat.patches 必须是列表")
    patch_dir = port_dir / COMPAT_DIR_NAME / COMPAT_PATCH_DIR_NAME
    patches = []
    seen = set()
    for index, item in enumerate(raw_patches):
        where = "compat.patches[%d]" % index
        entry = _expect_dict(item, where)
        _check_keys(entry, ("path", "reason", "anchor", "files", "scope",
                            "expected_removed_failures"),
                    where, warnings)
        path_text = _expect_str(entry.get("path"), where + ".path")
        name = normalize_corpus_rel(path_text, field_name=where + ".path")
        if name in seen:
            raise CompatError("%s.path 重复：%r" % (where, name))
        seen.add(name)
        patch_path = patch_dir / name
        if not patch_path.is_file():
            raise CompatError("%s.path 指向的文件不存在：%s" % (where, patch_path))
        reason = _expect_str(entry.get("reason"), where + ".reason")
        anchor = _expect_str(entry.get("anchor"), where + ".anchor", allow_empty=True)
        files = _expect_str_list(entry.get("files"), where + ".files")
        if not files:
            raise CompatError("%s.files 必须声明补丁触碰的语料文件（相对 ERB/）" % where)
        files_norm = tuple(normalize_corpus_rel(f, field_name=where + ".files")
                           for f in files)
        if len(files_norm) != len(set(files_norm)):
            raise CompatError("%s.files 有重复项" % where)
        scope = _expect_str(entry.get("scope") or "mixed", where + ".scope")
        if scope not in PATCH_SCOPES:
            raise CompatError("%s.scope 必须是 %s，实际 %r" % (where, list(PATCH_SCOPES), scope))
        expected = entry.get("expected_removed_failures")
        if expected is not None:
            expected = _expect_int(expected, where + ".expected_removed_failures")
            if expected < 0:
                raise CompatError("%s.expected_removed_failures 不能为负" % where)
        patches.append(PatchSpec(
            name=name, path=patch_path, reason=reason, anchor=anchor,
            files=files_norm, scope=scope, expected_removed_failures=expected))
    return tuple(patches)


def _parse_allowlist(port_dir: Path, raw_allowlist, warnings: list) -> AllowlistSpec:
    if raw_allowlist is None:
        return AllowlistSpec()
    entry = _expect_dict(raw_allowlist, "allowlist")
    _check_keys(entry, ("file",), "allowlist", warnings)
    file_text = entry.get("file")
    if file_text is None:
        return AllowlistSpec()
    name = normalize_corpus_rel(_expect_str(file_text, "allowlist.file"),
                                field_name="allowlist.file")
    path = port_dir / name
    if not path.is_file():
        raise CompatError("allowlist.file 指向的文件不存在：%s" % path)
    return AllowlistSpec(file=name, path=path)


def _parse_verification(raw_verification, warnings: list) -> VerifySpec:
    if raw_verification is None:
        return VerifySpec(smoke=DEFAULT_SMOKE_MODE)
    entry = _expect_dict(raw_verification, "verification")
    _check_keys(entry, ("smoke",), "verification", warnings)
    smoke = _expect_str(entry.get("smoke") or DEFAULT_SMOKE_MODE, "verification.smoke")
    if smoke not in SMOKE_MODES:
        raise CompatError("verification.smoke 必须是 %s，实际 %r"
                          % (list(SMOKE_MODES), smoke))
    return VerifySpec(smoke=smoke)


def _load_declared_manifest(repo: Path, port_id: str, path: Path) -> PortManifest:
    warnings = []
    source = str(path)
    try:
        text = path.read_text(encoding="utf-8-sig")
    except OSError as exc:
        raise CompatError("读不到 %s：%s" % (path, exc))
    data = _load_yaml_dict(text, source)
    _check_keys(data, ("schema", "id", "engine", "compat", "allowlist", "verification"),
                "compat.yaml", warnings)
    if "schema" not in data:
        raise CompatError("compat.yaml 缺 schema（契约 v1 必须是 schema: 1）")
    schema = _expect_int(data.get("schema"), "schema")
    if schema != COMPAT_SCHEMA_VERSION:
        raise CompatError("compat.yaml schema=%d，本仓只支持 %d"
                          % (schema, COMPAT_SCHEMA_VERSION))
    manifest_id = _expect_str(data.get("id"), "id")
    if manifest_id != port_id:
        raise CompatError("compat.yaml 的 id=%r 与端口目录名 %r 不一致"
                          % (manifest_id, port_id))
    engine_raw = _expect_dict(data.get("engine"), "engine")
    _check_keys(engine_raw, ("profile", "try"), "engine", warnings)
    profile = _expect_str(engine_raw.get("profile"), "engine.profile")
    if profile not in ENGINE_PROFILES:
        raise CompatError("engine.profile=%r 不在已知档位表 %s 里"
                          % (profile, sorted(ENGINE_PROFILES)))
    try_raw = _expect_str_list(engine_raw.get("try"), "engine.try")
    try_profiles = []
    for index, item in enumerate(try_raw):
        item_name = _expect_str(item, "engine.try[%d]" % index)
        if item_name not in ENGINE_PROFILES:
            raise CompatError("engine.try[%d]=%r 不在已知档位表 %s 里"
                              % (index, item_name, sorted(ENGINE_PROFILES)))
        try_profiles.append(item_name)
    if try_profiles and profile not in try_profiles:
        warnings.append("engine.profile=%r 不在 engine.try 列表里（首选档不会作为尝试顺序出现）"
                        % profile)
    compat_raw = _expect_dict(data.get("compat"), "compat")
    _check_keys(compat_raw, ("erb", "patches"), "compat", warnings)
    erb_names = _expect_str_list(compat_raw.get("erb"), "compat.erb")
    files, sources, legacy = _resolve_erb_sources(repo / "ports" / port_id, erb_names, warnings)
    _scan_stray_erb(repo / "ports" / port_id, files, warnings)
    patches = _parse_patches(repo / "ports" / port_id, compat_raw.get("patches"), warnings)
    allowlist = _parse_allowlist(repo / "ports" / port_id, data.get("allowlist"), warnings)
    verification = _parse_verification(data.get("verification"), warnings)
    return PortManifest(
        id=port_id, schema=schema, manifest_path=path,
        engine=EngineSpec(profile=profile, try_profiles=tuple(try_profiles),
                          source="compat.yaml"),
        erb=ErbOverlay(names=files, sources=sources, legacy=legacy),
        patches=patches, allowlist=allowlist, verification=verification,
        warnings=tuple(warnings), declared=True)


def _load_default_manifest(repo: Path, port_id: str) -> PortManifest:
    """无 compat.yaml 的向后兼容路径：默认空 manifest（零新增义务）。

    - engine：从 ports/<id>/engine.config.json 反推档位（只作为声明展示；出包仍按 games.tsv
      的 engine_try 尝试，与改动前一致）；
    - 补层：旧布局 compat/*.ERB 与 compat/erb/*.ERB 一并按名扫描（各打 warning），
      保证 10 个既有 PASS 包（akumamaid 的 compat/COMPAT_TR.ERB）行为不变；
    - 补丁：不应用（契约要求声明式；只告警）；
    - 容错清单：按旧文件名 parse-allowlist.tsv 探测（与改动前同口径）；
    - 冒烟：optional（默认空 manifest 不新增义务）。
    """
    warnings = []
    port_dir = repo / "ports" / port_id
    config, config_error = read_engine_config(port_dir)
    profile = profile_of_engine_config(config)
    if config_error:
        warnings.append("engine.config.json：%s（默认 manifest 不阻塞构建）" % config_error)
    elif not profile:
        warnings.append("engine.config.json 的 engine/version 不在已知档位表 %s 里"
                        % sorted(ENGINE_PROFILES))
    names = []
    sources = []
    legacy_names = []
    legacy_dir = port_dir / COMPAT_DIR_NAME
    if legacy_dir.is_dir():
        for path in sorted(legacy_dir.iterdir(), key=lambda p: p.name.lower()):
            if path.is_file() and path.suffix.lower() == ".erb":
                names.append(path.name)
                sources.append(path)
                legacy_names.append(path.name)
        if legacy_names:
            warnings.append(
                "旧目录布局 ports/%s/compat/*.ERB（%d 个）仍在使用：契约目标是 "
                "compat/erb/ + compat.yaml；迁移后本条会消失"
                % (port_id, len(legacy_names)))
    erb_dir = legacy_dir / COMPAT_ERB_DIR_NAME
    if erb_dir.is_dir():
        scanned = []
        for path in sorted(erb_dir.iterdir(), key=lambda p: p.name.lower()):
            if path.is_file() and path.suffix.lower() == ".erb" and path.name not in names:
                names.append(path.name)
                sources.append(path)
                scanned.append(path.name)
        if scanned:
            warnings.append(
                "缺 compat.yaml：按目录扫描到 compat/erb/ 下 %d 个 .ERB（顺序按文件名；"
                "请补 compat.yaml 显式声明）" % len(scanned))
    patch_dir = legacy_dir / COMPAT_PATCH_DIR_NAME
    if patch_dir.is_dir() and any(p.is_file() and p.suffix.lower() == ".patch"
                                  for p in patch_dir.iterdir()):
        warnings.append(
            "存在 compat/patches/*.patch 但缺 compat.yaml：按契约不应用（补丁必须声明式，"
            "否则无法核对 files/fuzz 判据）")
    allowlist_path = port_dir / PARSE_ALLOWLIST_NAME
    allowlist = (AllowlistSpec(file=PARSE_ALLOWLIST_NAME, path=allowlist_path)
                 if allowlist_path.is_file() else AllowlistSpec())
    return PortManifest(
        id=port_id, schema=COMPAT_SCHEMA_VERSION, manifest_path=None,
        engine=EngineSpec(profile=profile, try_profiles=(),
                          source="engine.config.json" if profile else "default"),
        erb=ErbOverlay(names=tuple(names), sources=tuple(sources),
                       legacy=tuple(legacy_names)),
        patches=(), allowlist=allowlist,
        verification=VerifySpec(smoke="optional"),
        warnings=tuple(warnings), declared=False)


def allowlist_entries(path: Path | None) -> list:
    """读降级切片清单的 文件:行号 条目（与 erbcc Main.kt 的读法同口径）。

    口径：去 BOM、跳空行与 # 注释、反斜杠归一成斜杠。为 None / 文件不存在 => 空列表。
    """
    if path is None or not path.is_file():
        return []
    entries = []
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    for raw in text.splitlines():
        token = raw.removeprefix("\ufeff").strip()
        if not token or token.startswith("#"):
            continue
        entries.append(token.replace("\\", "/"))
    return entries


def load_port_manifest(repo: Path, port_id: str) -> PortManifest:
    """读 ports/<id>/compat.yaml；缺文件走默认空 manifest（向后兼容，不抛）。"""
    if not ID_RE.match(port_id or ""):
        raise CompatError("非法 port id：%r" % port_id)
    path = repo / "ports" / port_id / COMPAT_YAML_NAME
    if path.is_file():
        return _load_declared_manifest(repo, port_id, path)
    return _load_default_manifest(repo, port_id)


# ------------------------------------------------------------------ 声明级结构自检（构建前闸）

def check_manifest_structure(manifest: PortManifest, repo: Path) -> tuple:
    """构建前的最小结构闸：返回 problems（空=通过）。不查「与出包印章一致」这类
    需要历史证据的不变量（那是 validate_port 的活）。"""
    problems = []
    if manifest.declared:
        if manifest.schema != COMPAT_SCHEMA_VERSION:
            problems.append("schema=%r（要求 %d）" % (manifest.schema, COMPAT_SCHEMA_VERSION))
        if manifest.engine.profile not in ENGINE_PROFILES:
            problems.append("engine.profile=%r 不在已知档位表里" % manifest.engine.profile)
        for name in manifest.engine.try_profiles:
            if name not in ENGINE_PROFILES:
                problems.append("engine.try 里有未知档位 %r" % name)
        for name in manifest.erb.names:
            try:
                normalize_erb_name(name)
            except CompatError as exc:
                problems.append(str(exc))
        for spec in manifest.patches:
            if spec.path is None or not spec.path.is_file():
                problems.append("补丁不存在：%r" % spec.name)
            if not spec.files:
                problems.append("补丁 %r 没有声明 files" % spec.name)
        if manifest.allowlist.file and (manifest.allowlist.path is None
                                        or not manifest.allowlist.path.is_file()):
            problems.append("allowlist 文件不存在：%r" % manifest.allowlist.file)
    else:
        # 默认 manifest：只做「器皿坏了要早说」的校验，绝不阻塞历史路径。
        if manifest.allowlist.file and (manifest.allowlist.path is None
                                        or not manifest.allowlist.path.is_file()):
            problems.append("legacy parse-allowlist.tsv 路径异常：%r" % manifest.allowlist.file)
    return tuple(problems)


def resolve_try_profiles(manifest: PortManifest, games_try: Sequence[str]) -> tuple:
    """出包尝试顺序：声明了 engine.try 用声明的；否则沿用 games.tsv（零行为变化）。"""
    profiles = tuple(manifest.engine.try_profiles) or tuple(
        p for p in games_try if str(p).strip())
    if not profiles:
        raise CompatError("port %r 没有任何可用引擎档（engine.try / games.tsv 都空）"
                          % manifest.id)
    for name in profiles:
        if name not in ENGINE_PROFILES:
            raise CompatError("尝试顺序里有未知档位 %r" % name)
    return profiles


# ------------------------------------------------------------------ 冒烟证据（契约 §4）

@dataclass(frozen=True)
class SmokeEvidence:
    path: Path | None = None
    status: str = "missing"  # pass / fail / missing / malformed
    detail: str = ""
    payload: dict = field(default_factory=dict)


def find_smoke_evidence(out_dir: Path, expected_sha: str = "") -> SmokeEvidence:
    """在 out/<id>/ 找 lane-24 统一验证接口产出的冒烟证据并核对字段。

    只读 out/：找不到 = missing（是否红由调用方按 smoke=required/optional 与 --strict 决定）；
    找到则必须 schema/id/apk/sha256/load_ok/config_ok/probe_ok 齐全且全 true、sha 与当前包一致。
    """
    candidates = [out_dir / name for name in SMOKE_EVIDENCE_NAMES]
    candidates.append(out_dir / "build-result.json")  # 允许结果文件内嵌 verify 段
    for path in candidates:
        if not path.is_file():
            continue
        import json

        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            return SmokeEvidence(path=path, status="malformed", detail="读不出来：%s" % exc)
        if not isinstance(raw, dict):
            continue
        payload = raw
        if path.name == BUILD_RESULT_NAME:
            nested = raw.get("verify") or raw.get("smoke")
            if not isinstance(nested, dict):
                continue
            payload = nested
        if "load_ok" not in payload and "probe_ok" not in payload:
            continue
        problems = []
        for key in ("load_ok", "config_ok", "probe_ok"):
            if payload.get(key) is not True:
                problems.append("%s=%r" % (key, payload.get(key)))
        sha = str(payload.get("sha256") or "").strip().lower()
        if expected_sha and sha and sha != expected_sha.lower():
            problems.append("sha256 与当前 APK 不一致（证据 %s… / 当前 %s…）"
                            % (sha[:12], expected_sha[:12]))
        errors = payload.get("errors")
        if isinstance(errors, list) and errors:
            problems.append("errors 非空：%s" % errors[:3])
        if problems:
            return SmokeEvidence(path=path, status="fail", detail="；".join(problems),
                                 payload=payload)
        return SmokeEvidence(path=path, status="pass",
                             detail="%s（load/config/probe 全 pass）" % path.name,
                             payload=payload)
    return SmokeEvidence(status="missing", detail="out/%s 下没有冒烟证据 JSON" % out_dir.name)


def verifier_script(repo: Path) -> Path | None:
    """lane-24 的统一验证脚本（契约 §4）；未落地返回 None（build_all 记 pending 不 fail）。"""
    script = repo / VERIFIER_SCRIPT_REL
    return script if script.is_file() else None
