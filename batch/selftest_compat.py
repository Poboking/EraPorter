#!/usr/bin/env python3
"""batch/selftest_compat.py —— 「每游戏兼容架构契约 v1」§2 六条不变量 + I7 包身份的自检。

契约正本：compat-series/research/COMPAT-ARCH-CONTRACT.md（共享根，不在本仓）。
本脚本**只用 Python 标准库**，不跑 gradle、不读 C:/game、**不碰仓内真实 ports/**：
所有 port 与语料都构造在 tempfile.mkdtemp() 下，跑完即删（--keep 可留）。

校验器分工（lane-21 已落地，边界写死）：
  - 六条不变量的**执行者** = 本文件内嵌的纯标准库参考实现（无 PyYAML 也能跑，可离线自检）；
  - lane-21 的 batch/compat_model.py 是 compat.yaml 的官方语义层（PyYAML 解析 + 补丁 fuzz=0 预演）：
    本脚本额外跑「对账用例」，把同一个临时 port 同时喂给官方模型与内嵌实现，两边结论必须一致——
    内嵌实现被官方模型证伪即判红，防止自检自欺（见 CASES 里 kind=parity 的两条）；
  - lane-21 的 batch/validate_port.py 是**出包后置闸**（读 build-result.json / APK 内 manifest /
    engine-profile 印章），与本脚本互补：本脚本管「构建前声明自洽」，它管「声明与真实产物一致」。
负例的判定不靠"手写一个错 issue"，而是先构造坏的 port 目录/坏补丁/坏清单，再让校验器拒绝；
原语料哈希一条还实跑一遍 stage+overlay+patch 参考流水线，证明源树未被改动。

用法：
    python batch/selftest_compat.py                 # 全部用例（含官方模型对账）
    python batch/selftest_compat.py --no-parity     # 跳过对账用例（无 PyYAML 的机器）
    python batch/selftest_compat.py --list          # 只列用例
    python batch/selftest_compat.py --verbose       # 每条用例打印判定细节
    python batch/selftest_compat.py --keep          # 保留临时目录（排障）

退出码：0 = 全部通过（正例通过 + 负例按预期被拒 + 对账通过/按环境跳过）；1 = 有偏差。
"""
from __future__ import annotations

import argparse
import dataclasses
import hashlib
import json
import re
import shutil
import sys
import tempfile
import traceback
from pathlib import Path

CONTRACT_HINT = "compat-series/research/COMPAT-ARCH-CONTRACT.md"
SCHEMA_VERSION = 1

# 已知引擎档的兜底投影：唯一事实源是 Kotera/specs/engine-profiles.input.yaml 的 targets 段，
# 运行时优先从 batch/build_all.py 的 ENGINE_PROFILES 读取（见 discover_known_profiles）。
FALLBACK_KNOWN_PROFILES = {
    "v24_1824": {"schema": 1, "engine": "v24", "version": "1824+v24"},
    "em_ee_1824_v22": {"schema": 1, "engine": "em_ee", "version": "1824+v22+EMv18+EEv57"},
    "snake_4981": {"schema": 1, "engine": "snake", "version": "4.981"},
}

SMOKE_RESULT_KEYS = ("load_ok", "config_ok", "probe_ok")


# --------------------------------------------------------------------------
# 通用小工具
# --------------------------------------------------------------------------

@dataclasses.dataclass(frozen=True)
class Issue:
    invariant: str
    code: str
    message: str

    def __str__(self) -> str:
        return "[%s/%s] %s" % (self.invariant, self.code, self.message)


def discover_known_profiles():
    """返回 (profiles dict, 来源说明)；优先吃 batch/build_all.py 的投影表。"""
    batch_dir = Path(__file__).resolve().parent
    if str(batch_dir) not in sys.path:
        sys.path.insert(0, str(batch_dir))
    try:
        import build_all  # noqa: PLC0415  —— 同目录脚本，只读常量

        profiles = getattr(build_all, "ENGINE_PROFILES", None)
        if isinstance(profiles, dict) and profiles:
            return dict(profiles), "batch/build_all.py:ENGINE_PROFILES（= specs/engine-profiles.input.yaml 投影）"
    except Exception:  # 外部运行时 build_all 不可导入也不致命
        pass
    return dict(FALLBACK_KNOWN_PROFILES), "内置投影（三档；build_all 不可导入时的兜底）"


def hash_tree(root: Path) -> str:
    """整棵目录的稳定指纹（相对路径 + 文件字节 sha256），用于「原语料一字未动」判据。"""
    root = Path(root)
    entries = []
    for path in sorted(p for p in root.rglob("*") if p.is_file()):
        rel = path.relative_to(root).as_posix()
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        entries.append("%s\0%s" % (rel, digest))
    return hashlib.sha256("\n".join(entries).encode("utf-8")).hexdigest()


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="") as handle:
        handle.write(text)


# --------------------------------------------------------------------------
# compat.yaml 的最小 YAML 子集解析（纯标准库；schema v1 够用）
# 支持：block mapping / block sequence / flow sequence [a, b] / 引号串 / int / bool / null / 注释。
# 不支持（也不需要）：flow mapping、多文档、锚点/别名、块标量。
# --------------------------------------------------------------------------

class CompatYamlError(ValueError):
    def __init__(self, line_no, message):
        super().__init__("compat.yaml 第 %d 行：%s" % (line_no, message))
        self.line_no = line_no


def _strip_comment(raw: str) -> str:
    out = []
    quote = ""
    for index, char in enumerate(raw):
        if quote:
            out.append(char)
            if char == quote and (index == 0 or raw[index - 1] != "\\"):
                quote = ""
            continue
        if char in "\"'":
            quote = char
            out.append(char)
        elif char == "#" and (index == 0 or raw[index - 1] in " \t"):
            break
        else:
            out.append(char)
    return "".join(out).rstrip()


def _split_kv(content: str):
    """在引号/flow 之外找第一个「: 或行尾 :」，返回 (key, rest)；找不到返回 None。"""
    quote = ""
    depth = 0
    for index, char in enumerate(content):
        if quote:
            if char == quote and (index == 0 or content[index - 1] != "\\"):
                quote = ""
            continue
        if char in "\"'":
            quote = char
        elif char in "[{":
            depth += 1
        elif char in "]}":
            depth = max(0, depth - 1)
        elif char == ":" and depth == 0:
            if index + 1 == len(content) or content[index + 1] in " \t":
                return content[:index].strip(), content[index + 1:].strip()
    return None


def _split_flow(inner: str, line_no: int):
    parts = []
    current = []
    quote = ""
    depth = 0
    for char in inner:
        if quote:
            current.append(char)
            if char == quote:
                quote = ""
            continue
        if char in "\"'":
            quote = char
            current.append(char)
        elif char in "[{":
            depth += 1
            current.append(char)
        elif char in "]}":
            depth -= 1
            current.append(char)
        elif char == "," and depth == 0:
            parts.append("".join(current))
            current = []
        else:
            current.append(char)
    if quote:
        raise CompatYamlError(line_no, "引号未闭合")
    parts.append("".join(current))
    return [part.strip() for part in parts if part.strip() != ""]


def _unquote(token: str, line_no: int) -> str:
    quote = token[0]
    body = token[1:-1]
    if quote == '"':
        return (
            body.replace("\\\\", "\\")
            .replace('\\"', '"')
            .replace("\\n", "\n")
            .replace("\\t", "\t")
        )
    return body.replace("''", "'")


def _parse_scalar(token: str, line_no: int):
    text = token.strip()
    if text.startswith("["):
        if not text.endswith("]"):
            raise CompatYamlError(line_no, "flow 列表 [ 未闭合")
        inner = text[1:-1].strip()
        if not inner:
            return []
        return [_parse_scalar(part, line_no) for part in _split_flow(inner, line_no)]
    if text.startswith("{"):
        raise CompatYamlError(line_no, "不支持 flow mapping（v1 schema 用 block mapping）")
    if len(text) >= 2 and text[0] == text[-1] and text[0] in "\"'":
        return _unquote(text, line_no)
    if text in ("true", "True", "TRUE"):
        return True
    if text in ("false", "False", "FALSE"):
        return False
    if text in ("null", "Null", "NULL", "~"):
        return None
    if re.fullmatch(r"-?\d+", text):
        return int(text)
    return text


def _parse_key(token: str, line_no: int) -> str:
    key = _parse_scalar(token, line_no)
    if not isinstance(key, str) or not key:
        raise CompatYamlError(line_no, "key 必须是非空字符串")
    return key


def _next_is_deeper(rows, index, indent) -> bool:
    return index < len(rows) and rows[index][1] > indent


def _parse_block(rows, index, indent):
    content = rows[index][2]
    if content == "-" or content.startswith("- "):
        return _parse_sequence(rows, index, indent)
    return _parse_mapping(rows, index, indent)


def _parse_mapping(rows, index, indent, seed=None):
    mapping = {}
    if seed is not None:
        key, value = seed
        mapping[key] = value
    while index < len(rows):
        line_no, line_indent, content = rows[index]
        if line_indent < indent:
            break
        if line_indent > indent:
            raise CompatYamlError(line_no, "缩进不一致（期望 %d 空格，实际 %d）" % (indent, line_indent))
        if content == "-" or content.startswith("- "):
            break  # 属于上一层的序列
        pair = _split_kv(content)
        if pair is None:
            raise CompatYamlError(line_no, "缺少 'key: value' 形式：%r" % content)
        key = _parse_key(pair[0], line_no)
        rest = pair[1]
        if key in mapping:
            raise CompatYamlError(line_no, "重复的 key：%s" % key)
        index += 1
        if rest:
            mapping[key] = _parse_scalar(rest, line_no)
        elif _next_is_deeper(rows, index, indent):
            mapping[key], index = _parse_block(rows, index, rows[index][1])
        else:
            mapping[key] = None
    return mapping, index


def _parse_sequence(rows, index, indent):
    sequence = []
    while index < len(rows):
        line_no, line_indent, content = rows[index]
        if line_indent < indent:
            break
        if line_indent > indent:
            raise CompatYamlError(line_no, "缩进不一致（期望 %d 空格，实际 %d）" % (indent, line_indent))
        if not (content == "-" or content.startswith("- ")):
            break
        body = content[2:].strip() if content.startswith("- ") else ""
        index += 1
        if not body:
            if _next_is_deeper(rows, index, indent):
                value, index = _parse_block(rows, index, rows[index][1])
            else:
                value = None
            sequence.append(value)
            continue
        pair = _split_kv(body)
        if pair is None:
            sequence.append(_parse_scalar(body, line_no))
            continue
        key = _parse_key(pair[0], line_no)
        rest = pair[1]
        item = {}
        if rest:
            item[key] = _parse_scalar(rest, line_no)
        elif _next_is_deeper(rows, index, indent):
            item[key], index = _parse_block(rows, index, rows[index][1])
        else:
            item[key] = None
        continuation_indent = indent + 2
        while index < len(rows) and rows[index][1] == continuation_indent:
            cont_no, _, cont_content = rows[index]
            if cont_content == "-" or cont_content.startswith("- "):
                break
            cont_pair = _split_kv(cont_content)
            if cont_pair is None:
                raise CompatYamlError(cont_no, "序列项内缺少 'key: value' 形式：%r" % cont_content)
            cont_key = _parse_key(cont_pair[0], cont_no)
            if cont_key in item:
                raise CompatYamlError(cont_no, "重复的 key：%s" % cont_key)
            index += 1
            if cont_pair[1]:
                item[cont_key] = _parse_scalar(cont_pair[1], cont_no)
            elif _next_is_deeper(rows, index, continuation_indent):
                item[cont_key], index = _parse_block(rows, index, rows[index][1])
            else:
                item[cont_key] = None
        sequence.append(item)
    return sequence, index


def parse_yaml(text: str) -> dict:
    """解析 compat.yaml 的 YAML 子集；失败抛 CompatYamlError（带行号）。"""
    rows = []
    for line_no, raw in enumerate(text.splitlines(), 1):
        if not raw.strip():
            continue
        leading = raw[: len(raw) - len(raw.lstrip(" \t"))]
        if "\t" in leading:
            raise CompatYamlError(line_no, "缩进只能用空格（YAML 禁用 tab）")
        body = _strip_comment(raw).rstrip()
        if not body.strip():
            continue
        indent = len(body) - len(body.lstrip(" "))
        rows.append((line_no, indent, body.strip()))
    if not rows:
        raise CompatYamlError(0, "文件为空")
    value, index = _parse_block(rows, 0, rows[0][1])
    if index != len(rows):
        raise CompatYamlError(rows[index][0], "无法解析的内容：%r" % rows[index][2])
    if not isinstance(value, dict):
        raise CompatYamlError(rows[0][0], "顶层必须是 mapping")
    return value


# --------------------------------------------------------------------------
# unified diff（fuzz=0）解析与严格应用
# --------------------------------------------------------------------------

class PatchError(ValueError):
    pass


HUNK_HEADER = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def canonical_corpus_path(raw: str):
    """把 diff 头 / yaml files 里的路径归一成「相对 ERB 根」的 posix 路径；非法返回 None。

    口径与官方 batch/compat_model.normalize_corpus_rel 对齐：路径一律**相对 ERB 根**
    （= <game_root>/ERB，与 parse-allowlist.tsv 同口径），只去掉 git diff 的 a/ b/ 前缀；
    **不**接受再带一层 ERB/ 的写法（那会被当成 ERB/ERB/…，官方模型也判错）。
    """
    if raw is None:
        return None
    text = str(raw).strip()
    if not text:
        return None
    text = text.replace("\\", "/")
    while text.startswith("./"):
        text = text[2:]
    if text.startswith("/"):
        return None
    parts = [part for part in text.split("/") if part not in ("", ".")]
    if not parts or any(part == ".." for part in parts):
        return None
    if parts[0] in ("a", "b") and len(parts) > 1:
        parts = parts[1:]
    if not parts:
        return None
    if any(":" in part for part in parts):
        return None
    return "/".join(parts)


def parse_unified_diff(text: str):
    lines = text.splitlines()
    files = []
    index = 0
    while index < len(lines):
        line = lines[index]
        if not line.strip():
            index += 1
            continue
        if not line.startswith("--- "):
            raise PatchError("第 %d 行不是 diff 头（期望 '--- '）：%r" % (index + 1, line))
        if index + 1 >= len(lines) or not lines[index + 1].startswith("+++ "):
            raise PatchError("第 %d 行后缺 '+++ ' 行" % (index + 1))
        old_path = line[4:].strip()
        new_path = lines[index + 1][4:].strip()
        if old_path == "/dev/null" or new_path == "/dev/null":
            raise PatchError("补丁不允许新增/删除文件（只允许改既有语料文件）")
        path = canonical_corpus_path(new_path)
        if path is None:
            raise PatchError("diff 路径非法或越界：%r" % new_path)
        index += 2
        hunks = []
        while index < len(lines) and lines[index].startswith("@@"):
            hunk, index = _parse_hunk(lines, index)
            hunks.append(hunk)
        if not hunks:
            raise PatchError("文件 %s 的补丁没有任何 hunk" % path)
        files.append({"path": path, "hunks": hunks})
    if not files:
        raise PatchError("补丁为空（没有 '--- / +++' 段）")
    return files


def _parse_hunk(lines, index):
    header = lines[index]
    match = HUNK_HEADER.match(header)
    if not match:
        raise PatchError("第 %d 行 hunk 头非法：%r" % (index + 1, header))
    old_start = int(match.group(1))
    old_count = int(match.group(2)) if match.group(2) is not None else 1
    new_start = int(match.group(3))
    new_count = int(match.group(4)) if match.group(4) is not None else 1
    index += 1
    body = []
    while index < len(lines):
        line = lines[index]
        if line.startswith("@@") or line.startswith("--- "):
            break
        if line.startswith("\\"):
            index += 1  # "\ No newline at end of file"：参考实现不区分末行换行
            continue
        if line == "":
            body.append(" ")
            index += 1
            continue
        marker = line[:1]
        if marker not in " +-":
            raise PatchError("第 %d 行 hunk 体标记非法：%r" % (index + 1, line))
        body.append(line)
        index += 1
    old_lines = [entry[1:] for entry in body if entry[0] in " -"]
    new_lines = [entry[1:] for entry in body if entry[0] in " +"]
    if len(old_lines) != old_count:
        raise PatchError("hunk @@ -%d,%d 的旧侧行数不符：头写 %d，实际 %d"
                         % (old_start, old_count, old_count, len(old_lines)))
    if len(new_lines) != new_count:
        raise PatchError("hunk @@ -%d,%d 的新侧行数不符：头写 %d，实际 %d"
                         % (old_start, old_count, new_count, len(new_lines)))
    return {
        "old_start": old_start,
        "old_count": old_count,
        "new_start": new_start,
        "new_count": new_count,
        "body": body,
    }, index


def _read_lines_preserve(path: Path):
    with open(path, "r", encoding="utf-8", newline="") as handle:
        text = handle.read()
    return text, text.splitlines(keepends=True)


def _split_eol(line: str):
    for eol in ("\r\n", "\n", "\r"):
        if line.endswith(eol):
            return line[: -len(eol)], eol
    return line, ""


def apply_file_patch(erb_root: Path, file_patch) -> str:
    """把单个文件的补丁严格应用到 erb_root 下（fuzz=0：必须命中 header 声明的行号）。返回新文本。"""
    target = Path(erb_root) / file_patch["path"]
    if not target.is_file():
        raise PatchError("补丁目标文件不存在：%s" % file_patch["path"])
    original_text, raw_lines = _read_lines_preserve(target)
    contents = []
    eols = []
    for raw_line in raw_lines:
        body, eol = _split_eol(raw_line)
        contents.append(body)
        eols.append(eol)
    default_eol = next((eol for eol in eols if eol), "\n")
    hunks = sorted(file_patch["hunks"], key=lambda hunk: hunk["old_start"])
    plans = []
    previous_end = 0
    for hunk in hunks:
        start = hunk["old_start"] - 1
        expected = [entry[1:] for entry in hunk["body"] if entry[0] in " -"]
        if start < 0:
            raise PatchError("hunk 行号必须 >= 1")
        if start < previous_end:
            raise PatchError("hunk 重叠（@@ -%d 起）" % hunk["old_start"])
        if start + len(expected) > len(contents):
            raise PatchError("hunk 超出文件末尾：@@ -%d,%d（文件 %d 行）"
                             % (hunk["old_start"], len(expected), len(contents)))
        actual = contents[start: start + len(expected)]
        if actual != expected:
            raise PatchError(
                "上下文不匹配（fuzz 必须为 0）：%s @@ -%d,%d\n  期望：%r\n  实际：%r"
                % (file_patch["path"], hunk["old_start"], len(expected),
                   expected[:3], actual[:3])
            )
        replacement = [entry[1:] for entry in hunk["body"] if entry[0] in " +"]
        previous_end = start + len(expected)
        plans.append((start, len(expected), replacement))
    for start, old_length, replacement in reversed(plans):
        contents[start: start + old_length] = list(replacement)
        eols[start: start + old_length] = [default_eol] * len(replacement)
    if contents and not original_text.endswith(("\n", "\r")):
        eols[-1] = ""
    return "".join(body + eol for body, eol in zip(contents, eols))


# --------------------------------------------------------------------------
# port 模型加载 + 六条不变量校验（内嵌参考实现，lane-21 落地后由外部实现替换）
# --------------------------------------------------------------------------

def load_compat_doc(port_dir: Path) -> dict:
    yaml_path = Path(port_dir) / "compat.yaml"
    if not yaml_path.is_file():
        raise CompatYamlError(0, "缺 compat.yaml（%s）" % yaml_path)
    try:
        text = yaml_path.read_text(encoding="utf-8-sig")
    except OSError as exc:
        raise CompatYamlError(0, "读 compat.yaml 失败：%s" % exc)
    return parse_yaml(text)


def _as_dict(value):
    return value if isinstance(value, dict) else {}


def _as_list(value):
    return value if isinstance(value, list) else []


def _compat_section(doc: dict) -> dict:
    return _as_dict(doc.get("compat"))


def _normalize_failure(item: str) -> str:
    # 与 erbcc 的容错清单读法同口径（Main.kt：去 BOM/trim/反斜杠归一，不做 ERB/ 前缀剥离）。
    text = str(item).strip().replace("\\", "/")
    while text.startswith("./"):
        text = text[2:]
    return text


def _parse_allowlist_file(path: Path):
    entries = []
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        text = raw.strip()
        if not text or text.startswith("#"):
            continue
        entries.append(_normalize_failure(text))
    return entries


def _check_schema(port_dir: Path, doc: dict):
    issues = []
    schema = doc.get("schema")
    if schema != SCHEMA_VERSION:
        issues.append(Issue("I1", "I1_SCHEMA_UNSUPPORTED",
                            "compat.yaml schema=%r，本仓只认 %d" % (schema, SCHEMA_VERSION)))
    doc_id = doc.get("id")
    if not isinstance(doc_id, str) or not doc_id.strip():
        issues.append(Issue("I1", "I1_ID_INVALID", "compat.yaml 缺 id 或 id 非字符串"))
    elif doc_id != port_dir.name:
        issues.append(Issue("I1", "I1_ID_MISMATCH",
                            "compat.yaml id=%r 与端口目录名 %r 不一致" % (doc_id, port_dir.name)))
    return issues


def _check_engine(port_dir: Path, doc: dict, known_profiles: dict):
    issues = []
    engine = _as_dict(doc.get("engine"))
    if not engine:
        issues.append(Issue("I1", "I1_ENGINE_MISSING", "compat.yaml 缺 engine 段"))
        return issues
    profile = engine.get("profile")
    if not isinstance(profile, str) or profile not in known_profiles:
        issues.append(Issue(
            "I1", "I1_PROFILE_UNKNOWN",
            "engine.profile=%r 不在已知档位表（%s）" % (profile, ", ".join(sorted(known_profiles)))))
        profile = None
    try_order = engine.get("try")
    if try_order is not None:
        if not isinstance(try_order, list) or not try_order:
            issues.append(Issue("I1", "I1_TRY_INVALID", "engine.try 必须是非空列表"))
        else:
            unknown = [item for item in try_order if item not in known_profiles]
            if unknown:
                issues.append(Issue("I1", "I1_TRY_INVALID",
                                    "engine.try 含未知档位：%s" % ", ".join(map(str, unknown))))
            elif profile is not None and try_order[0] != profile:
                issues.append(Issue(
                    "I1", "I1_TRY_ORDER",
                    "engine.try 首项 %r 必须等于首选档 profile %r" % (try_order[0], profile)))
    config_path = port_dir / "engine.config.json"
    if not config_path.is_file():
        issues.append(Issue("I1", "I1_CONFIG_MISSING", "缺 engine.config.json"))
        return issues
    try:
        config = json.loads(config_path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        issues.append(Issue("I1", "I1_CONFIG_INVALID", "engine.config.json 解析失败：%s" % exc))
        return issues
    if profile is not None and config != known_profiles[profile]:
        issues.append(Issue(
            "I1", "I1_CONFIG_MISMATCH",
            "engine.config.json=%s 与档位 %s 的配置 %s 不一致"
            % (json.dumps(config, ensure_ascii=False, sort_keys=True),
               profile, json.dumps(known_profiles[profile], ensure_ascii=False, sort_keys=True))))
    return issues


def _check_patches(port_dir: Path, corpus_root: Path, doc: dict):
    issues = []
    compat = _compat_section(doc)
    erb_root = Path(corpus_root) / "ERB"
    overlay_dir = port_dir / "compat" / "erb"
    overlay = compat.get("erb")
    if overlay is not None:
        if not isinstance(overlay, list) or any(not isinstance(item, str) for item in overlay):
            issues.append(Issue("§3", "P_OVERLAY_INVALID", "compat.erb 必须是字符串列表"))
        else:
            for name in overlay:
                if not (overlay_dir / name).is_file():
                    issues.append(Issue(
                        "§3", "P_OVERLAY_MISSING",
                        "compat.erb 列出的补层文件不存在：compat/erb/%s" % name))
    patches = compat.get("patches")
    if patches is None:
        return issues
    if not isinstance(patches, list):
        issues.append(Issue("I2", "I2_PATCHES_INVALID", "compat.patches 必须是列表"))
        return issues
    for order, entry in enumerate(patches):
        if not isinstance(entry, dict):
            issues.append(Issue("I2", "I2_PATCHES_INVALID", "patches[%d] 必须是 mapping" % order))
            continue
        patch_name = entry.get("path")
        if not isinstance(patch_name, str) or not patch_name.strip():
            issues.append(Issue("I2", "I2_PATCH_PATH_INVALID", "patches[%d] 缺 path" % order))
            continue
        patch_path = port_dir / "compat" / "patches" / patch_name
        if not patch_path.is_file():
            issues.append(Issue(
                "I2", "I2_PATCH_MISSING",
                "补丁文件不存在：compat/patches/%s" % patch_name))
            continue
        reason = entry.get("reason")
        if not isinstance(reason, str) or not reason.strip():
            issues.append(Issue("I3", "I3_MISSING_REASON",
                                "补丁 %s 缺 reason（必须写为什么改）" % patch_name))
        anchor = entry.get("anchor")
        if not isinstance(anchor, str) or not anchor.strip():
            issues.append(Issue(
                "I3", "I3_MISSING_ANCHOR",
                "补丁 %s 缺 anchor（C# 锚 或 TODO(verify)）" % patch_name))
        declared_raw = entry.get("files")
        if not isinstance(declared_raw, list) or not declared_raw:
            issues.append(Issue(
                "I2", "I2_FILES_INVALID",
                "补丁 %s 缺 files（必须声明只改哪些文件）" % patch_name))
            continue
        declared = []
        for raw in declared_raw:
            canonical = canonical_corpus_path(raw)
            if canonical is None:
                issues.append(Issue("I2", "I2_FILES_INVALID",
                                    "补丁 %s 的 files 含非法路径：%r" % (patch_name, raw)))
            else:
                declared.append(canonical)
        for path in declared:
            if not (erb_root / path).is_file():
                issues.append(Issue(
                    "I2", "I2_FILE_ABSENT",
                    "补丁 %s 声明的文件在 pristine 语料里不存在：ERB/%s" % (patch_name, path)))
        try:
            text = patch_path.read_text(encoding="utf-8-sig")
            file_patches = parse_unified_diff(text)
        except (OSError, PatchError) as exc:
            issues.append(Issue("I2", "I2_PATCH_PARSE",
                                "补丁 %s 解析失败：%s" % (patch_name, exc)))
            continue
        patched_paths = [file_patch["path"] for file_patch in file_patches]
        missing_from_declared = [path for path in patched_paths if path not in declared]
        missing_from_patch = [path for path in declared if path not in patched_paths]
        if missing_from_declared or missing_from_patch:
            issues.append(Issue(
                "I2", "I2_FILES_MISMATCH",
                "补丁 %s 实际改动与 files 声明不一致：未声明=%s，声明但未改=%s"
                % (patch_name, missing_from_declared or "无", missing_from_patch or "无")))
        for file_patch in file_patches:
            target = erb_root / file_patch["path"]
            if not target.is_file():
                issues.append(Issue(
                    "I2", "I2_FILE_ABSENT",
                    "补丁 %s 改的文件在 pristine 语料里不存在：ERB/%s"
                    % (patch_name, file_patch["path"])))
                continue
            try:
                apply_file_patch(erb_root, file_patch)
            except (OSError, PatchError) as exc:
                issues.append(Issue(
                    "I2", "I2_PATCH_APPLY",
                    "补丁 %s 对 pristine 语料不可应用（fuzz 必须为 0）：%s" % (patch_name, exc)))
    return issues


def _check_allowlist(port_dir: Path, doc: dict, compile_failures):
    issues = []
    allow = doc.get("allowlist")
    failure_set = None if compile_failures is None else {
        _normalize_failure(item) for item in compile_failures
    }
    if allow is None:
        if failure_set:
            issues.append(Issue(
                "I4", "I4_STRICT_HAS_FAILURES",
                "strict 档（无 allowlist）要求失败集合为空，实际 %d 条：%s"
                % (len(failure_set), ", ".join(sorted(failure_set)[:5]))))
        return issues
    if not isinstance(allow, dict):
        issues.append(Issue("I4", "I4_ALLOWLIST_INVALID", "allowlist 必须是 mapping"))
        return issues
    file_name = allow.get("file")
    if not isinstance(file_name, str) or not file_name.strip():
        issues.append(Issue("I4", "I4_ALLOWLIST_INVALID", "allowlist 缺 file 字段"))
        return issues
    allow_path = port_dir / file_name
    if not allow_path.is_file():
        issues.append(Issue("I4", "I4_ALLOWLIST_FILE_MISSING",
                            "allowlist 文件不存在：%s" % file_name))
        return issues
    try:
        entries = _parse_allowlist_file(allow_path)
    except OSError as exc:
        issues.append(Issue("I4", "I4_ALLOWLIST_FILE_MISSING",
                            "allowlist 文件读取失败：%s" % exc))
        return issues
    if len(entries) != len(set(entries)):
        duplicates = sorted({entry for entry in entries if entries.count(entry) > 1})
        issues.append(Issue("I4", "I4_DUPLICATE_ENTRY",
                            "allowlist 有重复条目：%s" % ", ".join(duplicates[:5])))
    if failure_set is None:
        return issues
    actual = set(entries)
    stale = actual - failure_set
    unexpected = failure_set - actual
    if stale:
        issues.append(Issue(
            "I4", "I4_STALE_ALLOWLIST",
            "allowlist 有 %d 条本次未命中（源已修好 / 行号漂移 / 包没在语料根）：%s"
            % (len(stale), ", ".join(sorted(stale)[:5]))))
    if unexpected:
        issues.append(Issue(
            "I4", "I4_UNEXPECTED_FAILURE",
            "容错清单外的失败 %d 条（兼容档不放行）：%s"
            % (len(unexpected), ", ".join(sorted(unexpected)[:5]))))
    return issues


def _check_corpus_hashes(corpus_before_sha, corpus_after_sha):
    if corpus_before_sha is None or corpus_after_sha is None:
        return []
    if str(corpus_before_sha) != str(corpus_after_sha):
        return [Issue("I5", "I5_CORPUS_MUTATED",
                      "原语料哈希变化：before=%s… after=%s…（补层/补丁只许作用于 staging 副本）"
                      % (str(corpus_before_sha)[:12], str(corpus_after_sha)[:12]))]
    return []


def _check_smoke(doc: dict, smoke_json, port_dir: Path):
    issues = []
    verification = _as_dict(doc.get("verification"))
    mode = verification.get("smoke", "required")
    if mode not in ("required", "optional"):
        return [Issue("I6", "I6_BAD_MODE",
                      "verification.smoke=%r，只认 required|optional" % (mode,))]
    if smoke_json is None:
        if mode == "required":
            issues.append(Issue(
                "I6", "I6_SMOKE_MISSING",
                "verification.smoke=required，但没有提供 vmdbg 冒烟 pass 证据 JSON"))
        return issues
    path = Path(smoke_json)
    if not path.is_file():
        return [Issue("I6", "I6_SMOKE_MISSING", "冒烟证据文件不存在：%s" % path)]
    try:
        payload = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        return [Issue("I6", "I6_SMOKE_FAIL", "冒烟证据 JSON 解析失败：%s" % exc)]
    if not isinstance(payload, dict):
        return [Issue("I6", "I6_SMOKE_FAIL", "冒烟证据顶层必须是 mapping")]
    problems = []
    for key in SMOKE_RESULT_KEYS:
        if payload.get(key) is not True:
            problems.append("%s!=true" % key)
    if payload.get("errors"):
        problems.append("errors=%d 条" % len(payload.get("errors")))
    if payload.get("schema") != SCHEMA_VERSION:
        problems.append("schema=%r" % payload.get("schema"))
    doc_id = doc.get("id")
    if payload.get("id") != doc_id:
        problems.append("id=%r!=%r" % (payload.get("id"), doc_id))
    if problems:
        issues.append(Issue("I6", "I6_SMOKE_FAIL",
                            "冒烟未 pass：%s" % "；".join(problems)))
    return issues


def _check_package_identity(port_dir, doc, apk_package=None, games_application_id=None):
    """I7：包身份闸（APK 实测包名 / profile.json / games.tsv 三处一致）。

    判据与真闸 batch/validate_port.py 的 judge_package_identity 同口径：
      - profile 缺 applicationId     -> 跳过（不是红）
      - 没有 APK 实测包名（未给/读不出）-> 跳过（真闸记 WARN，不判红）
      - APK 包名 != profile 包名      -> FAIL（点名两侧值）
      - games.tsv application_id != profile 包名 -> FAIL
    """
    profile_path = Path(port_dir) / "profile.json"
    profile_app_id = ""
    if profile_path.is_file():
        try:
            payload = json.loads(profile_path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError):
            payload = {}
        if isinstance(payload, dict):
            profile_app_id = str(payload.get("applicationId") or "").strip()
    if not profile_app_id:
        return []
    if not apk_package:
        return []
    issues = []
    if apk_package != profile_app_id:
        issues.append(Issue(
            "I7", "I7_PACKAGE_MISMATCH",
            "APK 实测 package=%s 与 profile.json applicationId=%s 不一致（包名以 APK 为准）"
            % (apk_package, profile_app_id)))
    tsv_app_id = str(games_application_id or "").strip()
    if tsv_app_id and tsv_app_id != profile_app_id:
        issues.append(Issue(
            "I7", "I7_TSV_MISMATCH",
            "games.tsv application_id=%s 与 profile.json applicationId=%s 不一致"
            % (tsv_app_id, profile_app_id)))
    return issues


def validate_port(port_dir, corpus_root, *, known_profiles=None, compile_failures=None,
                  corpus_before_sha=None, corpus_after_sha=None, smoke_json=None,
                  apk_package=None, games_application_id=None):
    """契约 §2 六条不变量校验；返回 [Issue]。空列表 = 通过。

    参数：
      port_dir           ports/<id>/ 目录（含 compat.yaml / engine.config.json / compat/…）
      corpus_root        pristine 游戏根（含 ERB/），只读，绝不允许写入
      known_profiles     档位表 {profile_id: engine.config.json 期望内容}；None = 自动发现
      compile_failures   本次编译失败集合（文件:行号 列表）；None = 不做 I4 逐条对账
      corpus_before/after_sha  流水线前后的原语料整树哈希（I5）
      smoke_json         verify_apk_smoke.py 产出的 JSON 证据路径（I6）
      apk_package        aapt2 读到的 APK 包名（I7）；None = 无 APK 证据，跳过
      games_application_id  batch/games.tsv 该行的 application_id（I7）
    """
    port_dir = Path(port_dir)
    corpus_root = Path(corpus_root)
    profiles = dict(known_profiles) if known_profiles else discover_known_profiles()[0]
    issues = []
    try:
        doc = load_compat_doc(port_dir)
    except CompatYamlError as exc:
        return [Issue("YAML", "YAML_INVALID", str(exc))]
    issues.extend(_check_schema(port_dir, doc))
    if not isinstance(doc.get("id"), str) or not doc.get("id"):
        return issues
    issues.extend(_check_engine(port_dir, doc, profiles))
    issues.extend(_check_patches(port_dir, corpus_root, doc))
    issues.extend(_check_allowlist(port_dir, doc, compile_failures))
    issues.extend(_check_corpus_hashes(corpus_before_sha, corpus_after_sha))
    issues.extend(_check_smoke(doc, smoke_json, port_dir))
    issues.extend(_check_package_identity(port_dir, doc, apk_package=apk_package,
                                          games_application_id=games_application_id))
    return issues


# --------------------------------------------------------------------------
# §3 流水线参考实现（stage → erb overlay → patches），只作自检夹具
# --------------------------------------------------------------------------

class PipelineError(RuntimeError):
    pass


def simulate_pipeline(port_dir, corpus_root, workdir, *, mutate_source=False):
    """在 workdir 下重放契约 §3 的 1)–3) 步，返回 (before_sha, after_sha, staging)。

    - staging 是 corpus 的完整副本（自检夹具规模很小；生产由 build_all 用 junction/硬链接）；
    - overlay / patches 只写 staging，pristine corpus 必须保持字节不变；
    - mutate_source 仅作自检反证：模拟「错误地在原语料上落补丁」的坏流水线。
    """
    port_dir = Path(port_dir)
    corpus_root = Path(corpus_root)
    workdir = Path(workdir)
    doc = load_compat_doc(port_dir)
    compat = _compat_section(doc)
    before = hash_tree(corpus_root)
    staging = workdir / "staging"
    if staging.exists():
        shutil.rmtree(staging)
    staging.mkdir(parents=True, exist_ok=True)
    shutil.copytree(corpus_root, staging, dirs_exist_ok=True)
    erb_root = staging / "ERB"
    for name in _as_list(compat.get("erb")):
        source = port_dir / "compat" / "erb" / name
        if not source.is_file():
            raise PipelineError("compat/erb/%s 不存在（overlay 失败即停）" % name)
        _write_text(erb_root / name, source.read_text(encoding="utf-8-sig"))
    for entry in _as_list(compat.get("patches")):
        if not isinstance(entry, dict):
            raise PipelineError("compat.patches 项必须是 mapping")
        patch_path = port_dir / "compat" / "patches" / str(entry.get("path", ""))
        if not patch_path.is_file():
            raise PipelineError("compat/patches/%s 不存在（补丁失败即停）" % entry.get("path"))
        file_patches = parse_unified_diff(patch_path.read_text(encoding="utf-8-sig"))
        for file_patch in file_patches:
            new_text = apply_file_patch(erb_root, file_patch)
            _write_text(erb_root / file_patch["path"], new_text)
    if mutate_source:
        target = corpus_root / "ERB" / "SAMPLE.ERB"
        _write_text(target, target.read_text(encoding="utf-8-sig") + "@BROKEN_MUTATION\n")
    after = hash_tree(corpus_root)
    return before, after, staging


# --------------------------------------------------------------------------
# 官方模型对账（lane-21 batch/compat_model.py 已落地 ⇒ 优先复用其语义层做交叉验证）
# --------------------------------------------------------------------------

def discover_compat_model():
    """探测 batch/compat_model.py；返回 (module, 不可用原因)。"""
    batch_dir = Path(__file__).resolve().parent
    if str(batch_dir) not in sys.path:
        sys.path.insert(0, str(batch_dir))
    try:
        import compat_model  # noqa: PLC0415
    except Exception as exc:  # noqa: BLE001
        return None, "batch/compat_model.py 不可导入：%s" % exc
    missing = [name for name in
               ("load_port_manifest", "verify_patch_on_pristine", "check_manifest_structure")
               if not hasattr(compat_model, name)]
    if missing:
        return None, "compat_model 缺 API：%s" % ", ".join(missing)
    try:
        import yaml  # noqa: F401, PLC0415  —— 官方模型解析 compat.yaml 需要 PyYAML
    except ImportError:
        return None, "缺 PyYAML（官方模型解析 compat.yaml 需要；内嵌实现可独立跑）"
    return compat_model, ""


PARITY_SKIP = "SKIP"


def parity_baseline(fixture):
    """同一个临时 port 同时过官方模型与内嵌实现，字段/补丁预演/最终结论必须一致。"""
    compat_model, reason = discover_compat_model()
    if compat_model is None:
        return PARITY_SKIP, reason
    try:
        manifest = compat_model.load_port_manifest(fixture.repo, "demo")
    except Exception as exc:  # noqa: BLE001
        return False, "官方模型加载临时 port 失败：%s" % exc
    problems = []
    expected_fields = (
        ("schema", manifest.schema, 1),
        ("declared", manifest.declared, True),
        ("engine.profile", manifest.engine.profile, "v24_1824"),
        ("engine.try", tuple(manifest.engine.try_profiles),
         ("v24_1824", "em_ee_1824_v22", "snake_4981")),
        ("erb.names", tuple(manifest.erb.names), ("COMPAT_DEMO.ERB",)),
        ("allowlist.file", manifest.allowlist.file, "parse-allowlist.tsv"),
        ("verification.smoke", manifest.verification.smoke, "required"),
    )
    for name, actual, expected in expected_fields:
        if actual != expected:
            problems.append("%s=%r（官方）!= %r（期望）" % (name, actual, expected))
    if len(manifest.patches) != 1:
        problems.append("official patches=%d != 1" % len(manifest.patches))
    else:
        spec = manifest.patches[0]
        if tuple(spec.files) != ("SAMPLE.ERB",):
            problems.append("official patch.files=%r != ('SAMPLE.ERB',)" % (tuple(spec.files),))
        if "IdentifierDictionary.cs:389-394" not in spec.anchor:
            problems.append("official patch.anchor 丢锚：%r" % spec.anchor)
        if spec.scope != "runtime":
            problems.append("official patch.scope=%r != runtime" % spec.scope)
        preview = compat_model.verify_patch_on_pristine(
            fixture.corpus / "ERB", spec.path, spec.files)
        if not preview.ok:
            problems.append("官方 verify_patch_on_pristine 拒绝：%r" % (preview.errors,))
        elif tuple(preview.changed_files) != ("SAMPLE.ERB",):
            problems.append("official patch 触碰=%r != ('SAMPLE.ERB',)"
                            % (tuple(preview.changed_files),))
    structure = compat_model.check_manifest_structure(manifest, fixture.repo)
    if structure:
        problems.append("官方 check_manifest_structure 不过：%r" % (structure,))
    embedded = validate_port(fixture.port, fixture.corpus, **fixture.args())
    if embedded:
        problems.append("内嵌实现不通过：%s" % embedded[0])
    return (not problems), ("；".join(problems) if problems
                            else "官方模型字段/补丁预演/结构闸 + 内嵌实现结论一致（10 项）")


def gate_judge_crosscheck(apk_package, games_application_id, expect,
                          apk_name="demo.apk", profile_app_id="com.eraporter.demo"):
    """同一组输入喂给真闸 batch/validate_port.judge_package_identity，要求结论与期望一致。

    真闸不可导入（缺 PyYAML 等）时返回 PARITY_SKIP（字符串按环境跳过，不计红）。
    """
    try:
        import validate_port as gate  # noqa: PLC0415 —— 同目录的出包后置闸
    except Exception as exc:  # noqa: BLE001
        return PARITY_SKIP, "真闸 batch/validate_port.py 不可导入：%s" % exc
    judge = getattr(gate, "judge_package_identity", None)
    if judge is None:
        return PARITY_SKIP, "真闸缺 judge_package_identity（inv7 未接入）"
    status, detail = judge("demo", apk_name, apk_package, profile_app_id,
                           games_application_id)
    return (status == expect), "真闸结论 %s（期望 %s）：%s" % (status, expect, detail)


# --------------------------------------------------------------------------
# 用例夹具
# --------------------------------------------------------------------------

BASE_CORPUS = {
    "ERB/SAMPLE.ERB": "@SAMPLE\nPRINTFORM 旧行\nPRINTFORM 不变行\nRETURN\n",
    "ERB/OTHER.ERB": "@OTHER\nPRINTFORM 别的文件\nRETURN\n",
    "CSV/GameBase.csv": "0,サンプル\n",
}

BASE_PATCH = """\
--- a/SAMPLE.ERB
+++ b/SAMPLE.ERB
@@ -1,4 +1,5 @@
 @SAMPLE
-PRINTFORM 旧行
+PRINTFORM 新行
+PRINTFORM 追加行
 PRINTFORM 不变行
 RETURN
"""

BASE_YAML = """\
schema: 1
id: demo
engine:
  profile: v24_1824
  try: [v24_1824, em_ee_1824_v22, snake_4981]
compat:
  erb: [COMPAT_DEMO.ERB]
  patches:
    - path: demo-fix.patch
      reason: "演示补丁：替换一行并追加一行"
      anchor: "reference/emuera-cs/GameData/IdentifierDictionary.cs:389-394"
      files: ["SAMPLE.ERB"]
      scope: runtime
      expected_removed_failures: 1
allowlist:
  file: parse-allowlist.tsv
verification:
  smoke: required
"""

BASE_ALLOWLIST = "# demo：1 条在册降级\nSAMPLE.ERB:9\n"

COMPAT_ERB = "@TR_DEMO\nRETURN\n"

SMOKE_OK = {
    "schema": 1,
    "id": "demo",
    "apk": "out/demo/demo.apk",
    "sha256": "ab" * 32,
    "load_ok": True,
    "config_ok": True,
    "probe_ok": True,
    "errors": [],
    "duration_ms": 123,
}


PROFILE_OK = {
    "schema": 1,
    "gameName": "demo",
    "appLabel": "demo",
    "applicationId": "com.eraporter.demo",
}


class PortFixture:
    """一个临时 port + pristine 语料；所有写操作都在 self.tmp 下。"""

    known_profiles = None  # 由 run_selftest 注入

    def __init__(self, tmp: Path):
        self.tmp = Path(tmp)
        self.corpus = self.tmp / "corpus"
        # 官方模型 batch/compat_model.load_port_manifest(repo, id) 要吃 <repo>/ports/<id> 布局；
        # 这里给一个最小 repo 夹具（只含 ports/，加载 manifest 不需要 games.tsv / specs）。
        self.repo = self.tmp / "repo"
        self.port = self.repo / "ports" / "demo"
        self.yaml_text = BASE_YAML
        self.patch_text = BASE_PATCH
        self.allowlist_text = BASE_ALLOWLIST
        self.compat_erb = {"COMPAT_DEMO.ERB": COMPAT_ERB}
        self.config = {"schema": 1, "engine": "v24", "version": "1824+v24"}
        self.smoke_data = dict(SMOKE_OK)
        self.smoke_path = self.tmp / "smoke.json"
        self.drop = set()
        self.extra_corpus = {}
        self.extra_port = {}

    def write(self):
        files = dict(BASE_CORPUS)
        files.update(self.extra_corpus)
        for rel, text in files.items():
            _write_text(self.corpus / rel, text)
        port_files = {
            "compat.yaml": self.yaml_text,
            "engine.config.json": json.dumps(self.config, ensure_ascii=False, indent=2) + "\n",
            "parse-allowlist.tsv": self.allowlist_text,
            "compat/patches/demo-fix.patch": self.patch_text,
        }
        for name, text in self.compat_erb.items():
            port_files["compat/erb/%s" % name] = text
        port_files.update(self.extra_port)
        for rel, text in port_files.items():
            if rel in self.drop:
                continue
            _write_text(self.port / rel, text)
        self.smoke_path.write_text(json.dumps(self.smoke_data, ensure_ascii=False, indent=2) + "\n",
                                   encoding="utf-8")
        return self

    def corpus_failure(self):
        return ["SAMPLE.ERB:9"]

    def args(self, **overrides):
        # 默认给「冒烟 pass」证据：与 I6 无关的用例不该被 I6 拖红；I6 用例自己覆盖 smoke_json。
        kwargs = dict(known_profiles=self.known_profiles,
                      compile_failures=self.corpus_failure(),
                      smoke_json=self.smoke_path)
        kwargs.update(overrides)
        return kwargs


@dataclasses.dataclass
class CaseInput:
    port_dir: Path
    corpus_root: Path
    kwargs: dict
    precheck: object = None


CASES = []


def case(name, invariant, expect_valid, codes=(), kind="validator", note=""):
    def register(function):
        CASES.append({
            "name": name,
            "invariant": invariant,
            "expect_valid": expect_valid,
            "codes": tuple(codes),
            "kind": kind,
            "note": note,
            "fn": function,
        })
        return function
    return register


def _fresh(tmp: Path):
    return PortFixture(tmp)


# ---- I1：引擎档 -----------------------------------------------------------

@case("I1 正例：合法 port（合法档位 + 与 engine.config.json 一致）", "I1", True)
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I1 负例：engine.profile 不在已知档位表", "I1", False, ("I1_PROFILE_UNKNOWN",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("profile: v24_1824", "profile: v99_9999")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I1 负例：engine.config.json 与档位配置不一致", "I1", False, ("I1_CONFIG_MISMATCH",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.config = {"schema": 1, "engine": "v24", "version": "1824+v99"}
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I1 负例：engine.try 首项不是首选档", "I1", False, ("I1_TRY_ORDER",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        "try: [v24_1824, em_ee_1824_v22, snake_4981]",
        "try: [em_ee_1824_v22, v24_1824]")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I1 负例：compat.yaml id 与端口目录名不一致", "I1", False, ("I1_ID_MISMATCH",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("id: demo", "id: another_game")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


# ---- schema / YAML -------------------------------------------------------

@case("YAML 负例：缺 ':' 的坏 YAML", "YAML", False, ("YAML_INVALID",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = "schema: 1\nengine\n  profile: v24_1824\n"
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("YAML 负例：重复 key", "YAML", False, ("YAML_INVALID",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("schema: 1\n", "schema: 1\nschema: 1\n", 1)
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("YAML 负例：tab 缩进", "YAML", False, ("YAML_INVALID",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = "schema: 1\nengine:\n\tprofile: v24_1824\n"
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I1 负例：schema 版本不支持", "I1", False, ("I1_SCHEMA_UNSUPPORTED",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("schema: 1", "schema: 2", 1)
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


# ---- I2：补丁可应用且只改声明文件 ------------------------------------------

@case("I2 正例：补丁对 pristine 语料 fuzz=0 可应用", "I2", True)
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I2 负例：补丁上下文不匹配（fuzz>0 才能应用）", "I2", False, ("I2_PATCH_APPLY",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.patch_text = BASE_PATCH.replace("PRINTFORM 不变行", "PRINTFORM 已被别人改过")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I2 负例：补丁改了 files 未声明的文件", "I2", False, ("I2_FILES_MISMATCH",))
def _(tmp):
    fixture = _fresh(tmp)
    extra = """\
--- a/OTHER.ERB
+++ b/OTHER.ERB
@@ -1,3 +1,3 @@
 @OTHER
-PRINTFORM 别的文件
+PRINTFORM 偷偷改了别的文件
 RETURN
"""
    fixture.patch_text = BASE_PATCH + extra
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I2 负例：补丁文件缺失", "I2", False, ("I2_PATCH_MISSING",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.drop.add("compat/patches/demo-fix.patch")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I2 负例：files 声明的文件在 pristine 语料里不存在", "I2", False, ("I2_FILE_ABSENT",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        'files: ["SAMPLE.ERB"]', 'files: ["SAMPLE.ERB", "GHOST.ERB"]')
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


# ---- I3：补丁必须带 reason + anchor ---------------------------------------

@case("I3 负例：补丁缺 reason", "I3", False, ("I3_MISSING_REASON",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        '      reason: "演示补丁：替换一行并追加一行"\n', "")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I3 负例：补丁缺 anchor 且没有 TODO(verify)", "I3", False, ("I3_MISSING_ANCHOR",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        '      anchor: "reference/emuera-cs/GameData/IdentifierDictionary.cs:389-394"\n', "")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I3 正例：anchor 写 TODO(verify) 表示无锚待补（契约允许）", "I3", True)
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        '      anchor: "reference/emuera-cs/GameData/IdentifierDictionary.cs:389-394"',
        '      anchor: "TODO(verify)：四棵参考树无锚，出包后回填"')
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


# ---- I4：allowlist 与本次编译失败集合逐条相等 ------------------------------

@case("I4 正例：allowlist 与失败集合逐条相等", "I4", True)
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I4 负例：allowlist 多一条本次未命中的（过期）", "I4", False, ("I4_STALE_ALLOWLIST",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.allowlist_text = BASE_ALLOWLIST + "SAMPLE.ERB:11\n"
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I4 负例：失败清单外还有失败（allowlist 少登记）", "I4", False, ("I4_UNEXPECTED_FAILURE",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.allowlist_text = "# 空清单\n"
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I4 负例：strict 档（无 allowlist）却有失败", "I4", False, ("I4_STRICT_HAS_FAILURES",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        "allowlist:\n  file: parse-allowlist.tsv\n", "")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I4 正例：strict 档且失败集合为空", "I4", True)
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace(
        "allowlist:\n  file: parse-allowlist.tsv\n", "")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args(compile_failures=[]))


@case("I4 负例：allowlist 文件缺失", "I4", False, ("I4_ALLOWLIST_FILE_MISSING",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.drop.add("parse-allowlist.tsv")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I4 负例：allowlist 重复条目", "I4", False, ("I4_DUPLICATE_ENTRY",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.allowlist_text = "SAMPLE.ERB:9\nSAMPLE.ERB:9\n"
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


# ---- I5：原语料前后哈希不变 -----------------------------------------------

@case("I5 正例：stage→overlay→patch 之后常语料哈希不变", "I5", True)
def _(tmp):
    fixture = _fresh(tmp).write()
    workdir = fixture.tmp / "work"
    before, after, staging = simulate_pipeline(fixture.port, fixture.corpus, workdir)

    def precheck():
        problems = []
        if before != after:
            problems.append("原语料哈希变了")
        overlay = staging / "ERB" / "COMPAT_DEMO.ERB"
        if not overlay.is_file() or overlay.read_text(encoding="utf-8-sig") != COMPAT_ERB:
            problems.append("staging 里没有 overlay 补层")
        patched = (staging / "ERB" / "SAMPLE.ERB").read_text(encoding="utf-8-sig")
        expected = "@SAMPLE\nPRINTFORM 新行\nPRINTFORM 追加行\nPRINTFORM 不变行\nRETURN\n"
        if patched != expected:
            problems.append("staging 里补丁结果不符：%r" % patched)
        pristine = (fixture.corpus / "ERB" / "SAMPLE.ERB").read_text(encoding="utf-8-sig")
        if pristine != BASE_CORPUS["ERB/SAMPLE.ERB"]:
            problems.append("pristine 语料被改：%r" % pristine)
        return (not problems), "；".join(problems)

    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(corpus_before_sha=before, corpus_after_sha=after),
                     precheck=precheck)


@case("I5 负例：坏流水线把补丁落到原语料上（哈希变化被抓到）", "I5", False,
      ("I5_CORPUS_MUTATED",))
def _(tmp):
    fixture = _fresh(tmp).write()
    workdir = fixture.tmp / "work"
    before, after, _staging = simulate_pipeline(
        fixture.port, fixture.corpus, workdir, mutate_source=True)

    def precheck():
        return (before != after), "before=%s… after=%s…" % (before[:12], after[:12])

    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(corpus_before_sha=before, corpus_after_sha=after),
                     precheck=precheck)


@case("I5 负例：前后哈希对不上直接拒", "I5", False, ("I5_CORPUS_MUTATED",))
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(corpus_before_sha="aa" * 32, corpus_after_sha="bb" * 32))


# ---- I6：smoke=required 必须有 VM 冒烟 pass --------------------------------

@case("I6 正例：required + vmdbg 冒烟 pass 证据", "I6", True)
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(smoke_json=fixture.smoke_path))


@case("I6 负例：required 但没有冒烟证据", "I6", False, ("I6_SMOKE_MISSING",))
def _(tmp):
    fixture = _fresh(tmp).write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args(smoke_json=None))


@case("I6 负例：冒烟证据 probe_ok=false", "I6", False, ("I6_SMOKE_FAIL",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.smoke_data = dict(SMOKE_OK)
    fixture.smoke_data["probe_ok"] = False
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(smoke_json=fixture.smoke_path))


@case("I6 负例：verification.smoke 写错值", "I6", False, ("I6_BAD_MODE",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("smoke: required", "smoke: sometimes")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args())


@case("I6 正例：smoke=optional 时可不给证据", "I6", True)
def _(tmp):
    fixture = _fresh(tmp)
    fixture.yaml_text = BASE_YAML.replace("smoke: required", "smoke: optional")
    fixture.write()
    return CaseInput(fixture.port, fixture.corpus, fixture.args(smoke_json=None))


# ---- I7：包身份（APK 实测 == profile.json == games.tsv） -------------------

@case("I7 正例：APK 实测包名 == profile.json applicationId == games.tsv", "I7", True)
def _(tmp):
    fixture = _fresh(tmp)
    fixture.extra_port["profile.json"] = json.dumps(
        PROFILE_OK, ensure_ascii=False, indent=2) + "\n"
    fixture.write()

    def precheck():
        return gate_judge_crosscheck("com.eraporter.demo", "com.eraporter.demo", "PASS")

    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(apk_package="com.eraporter.demo",
                                  games_application_id="com.eraporter.demo"),
                     precheck=precheck)


@case("I7 负例：包名不一致（APK/games.tsv 与 profile.json 对不上）要 FAIL", "I7", False,
      ("I7_PACKAGE_MISMATCH",))
def _(tmp):
    fixture = _fresh(tmp)
    fixture.extra_port["profile.json"] = json.dumps(
        PROFILE_OK, ensure_ascii=False, indent=2) + "\n"
    fixture.write()

    def precheck():
        # 两种走形都必须判红：APK 侧改了 / games.tsv 侧改了（eraqueenaplus 的真实形态）。
        problems = []
        for label, apk_pkg, tsv_id in (
                ("APK 侧不一致", "com.eraporter.demoplus", "com.eraporter.demo"),
                ("games.tsv 侧不一致", "com.eraporter.demo", "com.eraporter.demoplus")):
            ok, detail = gate_judge_crosscheck(apk_pkg, tsv_id, "FAIL")
            if not ok:
                problems.append("%s：%s" % (label, detail))
        return (not problems), "；".join(problems)

    return CaseInput(fixture.port, fixture.corpus,
                     fixture.args(apk_package="com.eraporter.demoplus",
                                  games_application_id="com.eraporter.demo"),
                     precheck=precheck)


# ---- §3 流水线负例（不属于六条不变量，但同一套流水线纪律） ------------------

@case("§3 负例：compat.erb 列出的补层文件不存在 → 流水线失败即停", "§3", False,
      kind="pipeline")
def _(tmp):
    fixture = _fresh(tmp)
    fixture.drop.add("compat/erb/COMPAT_DEMO.ERB")
    fixture.write()
    try:
        simulate_pipeline(fixture.port, fixture.corpus, fixture.tmp / "work")
    except PipelineError as exc:
        return True, "按预期抛 PipelineError：%s" % exc
    except Exception as exc:  # noqa: BLE001
        return False, "抛了非 PipelineError：%s" % exc
    return False, "流水线没有报错（overlay 缺文件被静默跳过）"


@case("§3 负例：patches 里的补丁文件不存在 → 流水线失败即停", "§3", False, kind="pipeline")
def _(tmp):
    fixture = _fresh(tmp)
    fixture.drop.add("compat/patches/demo-fix.patch")
    fixture.write()
    try:
        simulate_pipeline(fixture.port, fixture.corpus, fixture.tmp / "work")
    except PipelineError as exc:
        return True, "按预期抛 PipelineError：%s" % exc
    except Exception as exc:  # noqa: BLE001
        return False, "抛了非 PipelineError：%s" % exc
    return False, "流水线没有报错（缺补丁被静默跳过）"


# ---- §2 对账：官方 compat_model（lane-21）与内嵌参考实现 --------------------

@case("对账正例：官方 compat_model 与内嵌实现读同一临时 port 结论一致", "§2", True,
      kind="parity")
def _(tmp):
    fixture = _fresh(tmp).write()
    return parity_baseline(fixture)


@case("对账负例：坏补丁两边都拒（官方 verify_patch_on_pristine 预演失败）", "§2", False,
      kind="parity")
def _(tmp):
    fixture = _fresh(tmp)
    fixture.patch_text = BASE_PATCH.replace("PRINTFORM 不变行", "PRINTFORM 已被别人改过")
    fixture.write()
    compat_model, reason = discover_compat_model()
    if compat_model is None:
        return PARITY_SKIP, reason
    try:
        manifest = compat_model.load_port_manifest(fixture.repo, "demo")
        spec = manifest.patches[0]
        preview = compat_model.verify_patch_on_pristine(
            fixture.corpus / "ERB", spec.path, spec.files)
    except Exception as exc:  # noqa: BLE001
        return False, "官方模型在坏补丁上报了非预期异常：%s" % exc
    if preview.ok:
        return False, "官方模型竟然接受了 fuzz>0 的坏补丁（对账失效）"
    return True, "官方模型按预期拒绝：%s" % (preview.errors,)


# --------------------------------------------------------------------------
# 用例运行器
# --------------------------------------------------------------------------

def run_selftest(args) -> int:
    known_profiles, profile_source = discover_known_profiles()
    PortFixture.known_profiles = known_profiles
    compat_model, model_reason = discover_compat_model()
    if compat_model is not None:
        model_status = "官方模型 batch/compat_model.py 可用 ⇒ 对账用例启用"
    else:
        model_status = "官方模型不可用 ⇒ 对账用例跳过（%s）" % model_reason

    selected = [entry for entry in CASES
                if (not args.only or args.only in entry["name"])
                and (not args.no_parity or entry["kind"] != "parity")]
    if not selected:
        print("没有匹配的用例：%r" % (args.only,), file=sys.stderr)
        return 1
    if args.list:
        for entry in selected:
            print("%-8s %-6s %s" % (entry["invariant"],
                                    "正例" if entry["expect_valid"] else "负例",
                                    entry["name"]))
        return 0

    tmp_root = Path(tempfile.mkdtemp(prefix="selftest-compat-"))
    print("== selftest_compat：契约 §2 六条不变量 + I7 包身份 + §3 流水线（临时目录，无 gradle）==")
    print("契约正本：%s" % CONTRACT_HINT)
    print("校验器：内嵌参考实现（纯标准库，无 PyYAML 也能跑）")
    print("对账：%s" % model_status)
    print("已知引擎档：%s（来源：%s）" % (", ".join(sorted(known_profiles)), profile_source))
    print("临时根：%s" % tmp_root)
    print("-" * 78)

    passed = 0
    failed = []
    skipped = 0
    positive = negative = 0
    for order, entry in enumerate(selected, 1):
        case_dir = tmp_root / ("case-%02d" % order)
        case_dir.mkdir(parents=True, exist_ok=True)
        detail = ""
        ok = False
        skip_case = False
        try:
            outcome = entry["fn"](case_dir)
            if entry["kind"] == "parity":
                status, detail = outcome
                skip_case = (status == PARITY_SKIP)
                ok = (status is True)
            elif entry["kind"] == "pipeline":
                ok, detail = outcome
            else:
                case_input = outcome
                precheck_ok = True
                if case_input.precheck is not None:
                    precheck_ok, precheck_detail = case_input.precheck()
                    if not precheck_ok:
                        detail = "前置断言失败：" + precheck_detail
                issues = validate_port(case_input.port_dir, case_input.corpus_root,
                                       **case_input.kwargs)
                valid = not issues
                ok = precheck_ok and (valid == entry["expect_valid"])
                detail = "issues=%d%s" % (
                    len(issues), "" if not issues else "：" + str(issues[0]))
                if ok and entry["codes"]:
                    actual_codes = {issue.code for issue in issues}
                    missing = [code for code in entry["codes"] if code not in actual_codes]
                    if missing:
                        ok = False
                        detail = "期望问题码 %s，实际 %s" % (missing, sorted(actual_codes))
        except Exception:  # noqa: BLE001 —— 用例自身炸了也要按 FAIL 记账
            ok = False
            detail = "用例异常：\n" + traceback.format_exc()
        if skip_case:
            skipped += 1
            print("[SKIP] %-8s %s（%s）" % (entry["invariant"], entry["name"], detail))
            continue
        if entry["expect_valid"]:
            positive += 1
        else:
            negative += 1
        if ok:
            passed += 1
            print("[PASS] %-8s %s" % (entry["invariant"], entry["name"]))
        else:
            failed.append(entry["name"])
            print("[FAIL] %-8s %s" % (entry["invariant"], entry["name"]))
            if detail:
                print("       %s" % detail.replace("\n", "\n       "))
        if args.verbose and ok and detail:
            print("       %s" % detail.replace("\n", "\n       "))

    print("-" * 78)
    total = passed + len(failed) + skipped
    print("通过 %d/%d（正例 %d、负例 %d；跳过 %d）"
          % (passed, total, positive, negative, skipped))
    if failed:
        print("失败用例：")
        for name in failed:
            print("  - %s" % name)
    if args.keep:
        print("临时目录已保留：%s" % tmp_root)
    else:
        shutil.rmtree(tmp_root, ignore_errors=True)
    print("exit %d" % (0 if not failed else 1))
    return 0 if not failed else 1


def build_parser():
    parser = argparse.ArgumentParser(
        description="契约 §2 六条不变量 + I7 包身份的自检（纯标准库；临时 port 目录；不跑 gradle）")
    parser.add_argument("--no-parity", action="store_true",
                        help="跳过与官方 batch/compat_model.py 的对账用例（无 PyYAML 的机器）")
    parser.add_argument("--only", default="", help="只跑名字包含该子串的用例")
    parser.add_argument("--list", action="store_true", help="只列用例，不执行")
    parser.add_argument("--verbose", action="store_true", help="打印每条用例的判定细节")
    parser.add_argument("--keep", action="store_true", help="保留临时目录（排障）")
    return parser


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    args = build_parser().parse_args(argv)
    return run_selftest(args)


if __name__ == "__main__":
    raise SystemExit(main())
