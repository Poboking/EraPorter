#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""APK 统一 vmdbg 冒烟验证（B3 架构实施 · 契约 §4「统一验证接口」的落地实现）。

一句话：从**待出货 APK** 里抽出桌面 VM 所需的 assets 子集，在临时目录里用 vmdbg 真装一遍、
真跑一次函数调用，输出版本化的机器可读 JSON，退出码给流水线判 fail-closed。

为什么是「抽 APK 里的产物」而不是用构建目录
--------------------------------------------------------------------------
出货形态 = APK 里那几份字节。构建目录里的是「本该进包」的候选；两者之间的差异（staging
串错、编码被转坏、产物与 package.report 不符）只有以 APK 为输入才验得到。判例：lane-11b
的 v1 P0 是 APK 内 assets/emuera.config 被写成含 992 个 U+FFFD 的合法 UTF-8 —— 编译面
全绿，只有拿 APK 字节去喂引擎才暴露（运行期 CompatiFuncArgAutoConvert=YES 失效 → CodeEE）。

三个判据（契约 §4 的 load_ok / config_ok / probe_ok）
--------------------------------------------------------------------------
1. load_ok —— 装配链跑通。做法不是「猜退出码」，而是一条**确定性阴性对照**：
   vmdbg call __ERATW_SMOKE_CONTROL_ABSENT__ 期望 status=NOT_FOUND / 退出码 2。
   这个状态只在「产物装载 + 侧车解析 + 会话装配」全部成功、到函数表查找才失败时出现；
   退出码 1（用法/装配失败）与它天然可分。阴性对照比拿探针结果反推干净：探针挂掉时
   仍能独立回答「装得起来吗」。
2. config_ok —— APK 内 assets/emuera.config 能被引擎读成预期语义。引擎侧**没有可观测
   通道**：三层配置链任一层解析中止都只是 emptyMap() + 静默回出厂值
   （BootHosts.kt:507；原版 ConfigData.cs:579-586 同款静默），不会让装配失败。
   所以本工具按 EmueraConfigParser.readConfigLines 的**同一解码判据**在 Python 侧复算：
   严格 UTF-8 → 失败才回落 windows-31J（cp932）→ 两条都失败 = UNREADABLE；再按
   splitReadAllLines 口径切行（CRLF / CR / LF，末行换行不产生空行）；U+FFFD > 0
   判 BROKEN（「合法 UTF-8 但内容已毁」的专有指纹，正是 lane-11b P0 的形态）。
   无 assets/emuera.config 的包按 ABSENT 且 pass：语料本就没有该文件，引擎走出厂
   默认链（实测 eraAWT / eraMaouEx），不能拿「缺文件」当红。
3. probe_ok —— 真执行语句。从 program.erbc 段 4（函数表）解析出「零形参 + 指令条数
   最少」的函数，逐个 vmdbg call 到第一个 status=PASS 为止（缺省最多 5 个候选）。
   选最小体是刻意的：冒烟只要证明「同一条 VM 真的能跑这条产物」，不该挑业务函数，
   更不该挑事件/方法函数（#FUNCTION 不许 CALL，侧车 flags 过滤见下）。
   probe.attempts 保留每个候选的真实读数（含 CODEEE / NOT_FOUND 及其 message），
   一个候选失败不算错 —— 那正是「换下一个」的动作留痕。

产物与退出码
--------------------------------------------------------------------------
JSON 落 --json-out（UTF-8；同时打到 stdout），必含契约 §4 的
schema/id/apk/sha256/load_ok/config_ok/probe_ok/errors/duration_ms，另带证据面
（artifacts / config 明细 / erbc / load.control / probe.attempts / integrity / vmdbg）。
退出码：0 = 三项全 true（pass）；1 = 冒烟红（JSON 里 errors 说明原因）；2 = 用法或
环境错误（APK 打不开、vmdbg 未构建、Java 找不到 —— 这类不是包的问题，流水线应分开处置）。

已知限制（写死在工具里，避免被当成「验过了」）
--------------------------------------------------------------------------
- 只解 assets/erbc.v1/** + assets/emuera.config + assets/engine-profile.json；
  CSV/、resources/ 不进桌面根。冒烟探针是最小体函数，不依赖这两棵树；**但**据此
  复跑业务函数前必须自己补 CSV/RESOURCES（lane-11b 首轮缺 CSV 曾让 PALIDX 读出空串，
  那是探针根装配问题，不是产品问题）。
- config_ok 只判「字节可解码 + 无 U+FFFD + 行结构」；不做**键值类型**的逐键校验
  （那要整张 ConfigSpec 注册表；坏的 value 类型在原版是「该层中止、其余层照旧」，
  与 FFFD 这种「键名全毁」不同级）。需要逐键对照时用 lane-20 的 config 审计。
- 产物新鲜度闸用 --no-digest-check 显式豁免：APK 内的 erbc 是**出货快照**，其
  compiler-digest 记录的是出包时的编译器；拿当前源码树重算必然不一致（实测
  akumamaid 17b72ab1 / eraAWT·eraMaouEx 34b88414，与当前 HEAD 源码树不同）。
  这是 eratw-dbg SKILL §7 点名的豁免姿势（「对拍旧产物显式 --no-digest-check」），
  不是绕过闸门偷懒 —— 本工具验的就是旧产物。
- vmdbg 必须**先构建**：
      cd Kotera && ./gradlew --configure-on-demand :tools:vmdbg:installDist
  （JAVA_HOME=C:/DSH/jdk17、GRADLE_USER_HOME=C:/DSH/gradle-home；构建要抢 build slot）。
- 堆：--xmx 缺省 4g（91 MB program + 1.8 MB 侧车实测富余）；>150 MB 产物建议 6g。

用法
--------------------------------------------------------------------------
    python devtools/verify_apk_smoke.py --apk <apk> --json-out <out.json> [--id <port id>]

    # 取证档：每次 vmdbg 的完整 stdout/stderr 落盘，保留解出的游戏根
    python devtools/verify_apk_smoke.py --apk out/akumamaid/x.apk \
        --json-out out/smoke/akumamaid.json --vmdbg-log-dir out/smoke/logs --keep-temp

    # 非默认位置：--java <java> --vmdbg-lib <install/vmdbg/lib>（或 env ERATW_VMDBG_LIB）
"""
from __future__ import annotations

import argparse
import hashlib
import datetime
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

# ---------------------------------------------------------------------------
# 契约与缺省值
# ---------------------------------------------------------------------------

SCHEMA_VERSION = 1
VMDBG_MAIN_CLASS = "com.eratw.port.vmdbg.MainKt"

#: 阴性对照函数名：产物里不可能存在；call 走到函数表查找才失败 = 装配链已通。
LOAD_CONTROL_FN = "__ERATW_SMOKE_CONTROL_ABSENT__"

DEFAULT_PROBE_STEPS = 20000  # probe 步数闸（最小体函数给足余量；非产品口径）
DEFAULT_PROBE_TRIES = 5      # 最多试几个候选（每个候选一次完整装载，实测 1.5–2 s/次）
DEFAULT_TIMEOUT_S = 300      # 单次 vmdbg 墙钟上限（冷启动 + 杀软扫描余量）

#: 只抽这几类 assets 条目：VM 装载面 + 配置链主文件 + 引擎印章（审计读数）。
ASSET_DIR_PREFIX = "assets/erbc.v1/"
ASSET_ROOT_FILES = ("assets/emuera.config", "assets/engine-profile.json")

#: 侧车 function 标志位中「事件 / 方法」两位（FuncMeta.F_EVENT=1 / F_METHOD=2）：
#: 这两类不是普通 CALL 目标（#FUNCTION 被 CALL 会 CodeEE，事件函数不进 sweep 口径），
#: probe 候选必须排除。位值锚：core-vm/src/main/kotlin/com/eratw/port/core/proc/FuncMeta.kt:334-335。
SIDECAR_EXCLUDED_FLAGS = 0x1 | 0x2

#: program.erbc 容器版本与段数配对（specs/erbc-format.md §2）。
ERBC_SECTION_COUNT = {1: 7, 2: 9}
ERBC_SECTION_FUNCTIONS = 4
ERBC_SECTION_CODE = 5
ERBC_INSTRUCTION_BYTES = 16  # 4 × u32

#: 侧车 function 行的解析（BootMetadata.kt:561-563 的线格式）：
#: function <index> <defIndex> "<key>" "<name>" <flags> <argInt> <argStr> <localSize> <localsSize> …
_SIDECAR_FUNCTION_RE = re.compile(
    r'^function (\d+) (\d+) "((?:[^"\\]|\\.)*)" "((?:[^"\\]|\\.)*)" (\d+) (\d+) (\d+) (\d+) (\d+)'
)
_KV_RE = re.compile(r"^([A-Za-z][A-Za-z0-9_-]*)=(.*)$")


# ---------------------------------------------------------------------------
# 通用小件
# ---------------------------------------------------------------------------


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path: Path, chunk: int = 1 << 20) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            block = handle.read(chunk)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def _decode_console(raw: bytes) -> tuple[str, str]:
    """解 vmdbg 的 stdout/stderr 字节。

    优先级 UTF-8 → GB18030（中文 Windows 控制台/异常文案）→ CP932（日文语料名）→
    UTF-8 replace。判据行（key=value）全是 ASCII，解码兜底只影响证据可读性。
    """
    for encoding in ("utf-8", "gb18030", "cp932"):
        try:
            return raw.decode(encoding), encoding
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", "replace"), "utf-8/replace"


def _split_read_all_lines(text: str) -> list[str]:
    """EmueraConfigParser.splitReadAllLines 的逐字复刻（CRLF / CR / LF 三种行尾）。

    锚：core-vm/src/main/kotlin/com/eratw/port/core/config/EmueraConfigParser.kt:560-582
    （原版 File.ReadAllLines，spec MinorShift.Emuera.Sub/EraStreamReader.cs:52）。
    末尾换行不产生尾随空行；空文本 = 0 行。
    """
    if text == "":
        return []
    out: list[str] = []
    start = 0
    i = 0
    while i < len(text):
        char = text[i]
        if char == "\r" or char == "\n":
            out.append(text[start:i])
            if char == "\r" and i + 1 < len(text) and text[i + 1] == "\n":
                i += 1  # CRLF 算一个行尾
            start = i + 1
        i += 1
    if start < len(text):
        out.append(text[start:])
    return out


def _first_kv_block(stdout: str) -> dict[str, str]:
    """取 vmdbg 输出里第一段 key=value 行（人读段在 --- 之后，不得混入）。"""
    out: dict[str, str] = {}
    for line in stdout.splitlines():
        stripped = line.strip()
        if stripped == "---" or stripped.startswith("--- "):
            break
        match = _KV_RE.match(stripped)
        if match:
            out[match.group(1)] = match.group(2)
    return out


def _safe_name(name: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]+", "_", name)[:80] or "fn"


# ---------------------------------------------------------------------------
# config 判据（复算引擎读取口径）
# ---------------------------------------------------------------------------


def parse_config_bytes(raw: bytes) -> dict:
    """按引擎读取口径判 emuera.config；返回证据 dict（status ∈ OK/UNREADABLE/BROKEN）。

    判据链（每条都能指到实现）：
    - 严格 UTF-8 解码；仅当 UTF-8 非法时回落 windows-31J（cp932）。锚
      EmueraConfigParser.readConfigLines（EmueraConfigParser.kt:523-551），
      原版回落口径 EncodingHandler.DetectEncoding（EncodingHandler.cs:15-41）。
    - 行切分走 _split_read_all_lines（同文件 :560-582）。
    - 第 0 行 BOM 字符剥除（ConfigFile.stripBom；EmueraConfigParser.kt:605 同款）。
    - U+FFFD > 0 ⇒ BROKEN：合法 UTF-8 但内容已毁（REPLACE 语义的残骸），
      键名与引擎注册表必然对不上，运行期静默回出厂值 —— lane-11b P0 的专有指纹。
    - 缺 ':' 分隔的行引擎记 NO_SEPARATOR 后**继续**（不中止），所以只进 warnings 不判红。
    """
    rec: dict = {
        "status": "OK",
        "source": "apk",
        "bytes": len(raw),
        "sha256": _sha256(raw),
        "encoding": None,
        "bom": raw[:3] == b"\xef\xbb\xbf",
        "lines": 0,
        "key_count": 0,
        "blank": 0,
        "comment": 0,
        "no_separator": 0,
        "fffd": 0,
        "errors": [],
        "warnings": [],
    }
    text: str | None = None
    try:
        text = raw.decode("utf-8")
        rec["encoding"] = "utf-8"
    except UnicodeDecodeError as utf8_error:
        try:
            text = raw.decode("cp932")
            rec["encoding"] = "cp932"
        except UnicodeDecodeError:
            rec["status"] = "UNREADABLE"
            rec["errors"].append(
                "emuera.config: neither strict UTF-8 nor windows-31J decodes "
                "(utf8 %s@%d; cp932 also failed)" % (utf8_error.reason, utf8_error.start)
            )
            return rec

    rec["fffd"] = text.count("\ufffd")
    lines = _split_read_all_lines(text)
    rec["lines"] = len(lines)
    for index, line in enumerate(lines):
        if index == 0 and line.startswith("\ufeff"):
            line = line[1:]
        if line == "":
            rec["blank"] += 1
            continue
        if line[0] == ";":
            rec["comment"] += 1
            continue
        if len(line.split(":")) < 2:
            rec["no_separator"] += 1
            rec["warnings"].append(
                "line %d: no ':' separator (engine: NO_SEPARATOR, continues)" % (index + 1)
            )
            continue
        rec["key_count"] += 1

    if rec["fffd"] > 0:
        rec["status"] = "BROKEN"
        rec["errors"].append(
            "emuera.config: %d U+FFFD replacement chars "
            "(valid UTF-8 but mojibake; key names no longer match the registry)" % rec["fffd"]
        )
    return rec


# ---------------------------------------------------------------------------
# program.erbc 函数表（probe 候选来源）
# ---------------------------------------------------------------------------


def _section_bounds(data: bytes, offsets: list[int]) -> list[tuple[int, int]]:
    """每段 [offset, end)。end = 下一个**非零**段的 offset，最后一个非零段到文件尾。"""
    present = sorted((off, idx) for idx, off in enumerate(offsets) if off)
    bounds: list[tuple[int, int]] = [(0, 0)] * len(offsets)
    for k, (off, idx) in enumerate(present):
        end = present[k + 1][0] if k + 1 < len(present) else len(data)
        if end < off or end > len(data):
            raise ValueError("section %d bounds [%d,%d) invalid (file %d B)" % (idx, off, end, len(data)))
        bounds[idx] = (off, end)
    return bounds


def parse_erbc_function_table(data: bytes) -> dict:
    """解析 .erbc v1/v2 的段 4 函数表，返回函数清单 + 每函数指令条数。

    格式锚：specs/erbc-format.md §2（文件头/段表）、§5.5（函数表）、§5.6（指令流 4×u32）。
    为什么 Python 自己解析而不用 vmdbg：probe 候选要按「指令条数最少」排 —— 只能从容器
    函数表的 entryPc 差值得到（侧车 program.meta 不带 entryPc）。解析面很小（段 4 一段），
    不引额外依赖。
    """
    if len(data) < 14 or data[:4] != b"ERBC":
        raise ValueError("not an erbc container (bad magic)")
    version, _flags, section_count = struct.unpack_from("<HHH", data, 4)
    if version not in ERBC_SECTION_COUNT:
        raise ValueError("unsupported erbc version %r" % (version,))
    if section_count != ERBC_SECTION_COUNT[version]:
        raise ValueError(
            "sectionCount %d != %d for version %d" % (section_count, ERBC_SECTION_COUNT[version], version)
        )
    header_bytes = 10 + 4 * section_count
    if len(data) < header_bytes:
        raise ValueError("truncated erbc header")
    offsets = list(struct.unpack_from("<%dI" % section_count, data, 10))
    for off in offsets:
        if off and (off < header_bytes or off >= len(data)):
            raise ValueError("section offset %d out of range (file %d B)" % (off, len(data)))
    bounds = _section_bounds(data, offsets)

    func_off, func_end = bounds[ERBC_SECTION_FUNCTIONS]
    if not func_off:
        raise ValueError("erbc has no function table section")
    func_count, entry_function, global_slots = struct.unpack_from("<III", data, func_off)
    code_off, code_end = bounds[ERBC_SECTION_CODE]
    if not code_off:
        raise ValueError("erbc has no code section")
    instruction_count = (code_end - code_off) // ERBC_INSTRUCTION_BYTES
    if instruction_count <= 0:
        raise ValueError("erbc code section is empty")

    # 段 4 布局：u32 funcCount / u32 entryFunction / u32 globalSlots / STRING_TABLE / records
    pos = func_off + 12
    if pos + 8 > func_end:
        raise ValueError("truncated function table header")
    str_count, str_data_len = struct.unpack_from("<II", data, pos)
    pos += 8
    str_offsets_end = pos + 4 * (str_count + 1)
    if str_offsets_end + str_data_len > func_end:
        raise ValueError("function-table string pool out of bounds")
    str_offsets = struct.unpack_from("<%dI" % (str_count + 1), data, pos)
    pool = data[str_offsets_end:str_offsets_end + str_data_len]
    pos = str_offsets_end + str_data_len

    def name_at(index: int) -> str:
        if index == 0xFFFFFFFF:
            return ""
        if index + 1 >= len(str_offsets):
            raise ValueError("function name index %d out of range" % index)
        lo, hi = str_offsets[index], str_offsets[index + 1]
        if lo > hi or hi > len(pool):
            raise ValueError("function name offsets [%d,%d) invalid" % (lo, hi))
        return pool[lo:hi].decode("utf-8")

    functions: list[dict] = []
    for i in range(func_count):
        if pos + 24 > func_end:
            raise ValueError("truncated function record #%d" % i)
        name_index, entry_pc, arity, slot_count, func_flags, label_count = struct.unpack_from(
            "<IiiIII", data, pos
        )
        pos += 24
        pos += 8 * label_count  # $label 平行表：本工具不需要
        if pos > func_end:
            raise ValueError("truncated function record #%d label table" % i)
        if entry_pc < 0 or entry_pc > instruction_count:
            raise ValueError(
                "function #%d entryPc %d out of range (instructions %d)" % (i, entry_pc, instruction_count)
            )
        functions.append(
            {
                "index": i,
                "name": name_at(name_index),
                "entry_pc": entry_pc,
                "arity": arity,
                "slot_count": slot_count,
                "flags": func_flags,
            }
        )
    # 函数表按代码生成顺序落盘，entryPc 单调不减；差值 = 函数体指令条数（末个到代码段尾）。
    for i, fn in enumerate(functions):
        nxt = functions[i + 1]["entry_pc"] if i + 1 < len(functions) else instruction_count
        if nxt < fn["entry_pc"]:
            raise ValueError(
                "function table entryPc not monotonic at #%d (%d -> %d)" % (i, fn["entry_pc"], nxt)
            )
        fn["instruction_count"] = nxt - fn["entry_pc"]

    return {
        "format_version": version,
        "instructions": instruction_count,
        "function_count": func_count,
        "entry_function": entry_function,
        "global_slots": global_slots,
        "functions": functions,
    }


def _unquote_sidecar_atom(raw: str) -> str:
    """侧车引号串是 JSON 风格转义（BootMetadata.kt 类文档）；解不动就按原样用。"""
    try:
        return json.loads('"' + raw + '"')
    except (ValueError, json.JSONDecodeError):
        return raw


def parse_sidecar_excluded_names(meta_path: Path) -> tuple[set[str], int]:
    """侧车里「事件 / 方法」函数的键名集合（probe 候选排除面）+ function 记录总数。"""
    excluded: set[str] = set()
    total = 0
    with open(meta_path, "r", encoding="utf-8", errors="replace") as handle:
        for line in handle:
            if not line.startswith("function "):
                continue
            match = _SIDECAR_FUNCTION_RE.match(line)
            if not match:
                continue
            total += 1
            flags = int(match.group(5))
            if flags & SIDECAR_EXCLUDED_FLAGS:
                excluded.add(_unquote_sidecar_atom(match.group(3)).upper())
                excluded.add(_unquote_sidecar_atom(match.group(4)).upper())
    return excluded, total


def select_probe_candidates(functions: list[dict], excluded_names: set[str], max_tries: int) -> list[dict]:
    """零形参、非事件/方法、名字可 CALL、指令条数最少的前 N 个。"""
    candidates = [
        fn
        for fn in functions
        if fn["arity"] == 0
        and fn["instruction_count"] >= 1
        and fn["name"]
        and "#" not in fn["name"]
        and fn["name"].upper() not in excluded_names
    ]
    candidates.sort(key=lambda fn: (fn["instruction_count"], fn["index"]))
    return candidates[:max_tries]


# ---------------------------------------------------------------------------
# APK 抽取 / vmdbg 定位与执行
# ---------------------------------------------------------------------------


def extract_assets(apk: Path, dest: Path) -> dict[str, dict]:
    """把 VM 装载面从 APK 解到 dest（= 桌面游戏根）。返回逐条 bytes/sha256。"""
    dest.mkdir(parents=True, exist_ok=True)
    artifacts: dict[str, dict] = {}
    with zipfile.ZipFile(apk) as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            name = info.filename
            if not (name.startswith(ASSET_DIR_PREFIX) or name in ASSET_ROOT_FILES):
                continue
            rel = name[len("assets/"):]
            data = zf.read(info)
            target = dest / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            artifacts[rel] = {"bytes": len(data), "sha256": _sha256(data)}
    return artifacts


def _is_vmdbg_lib(path: Path) -> bool:
    try:
        return path.is_dir() and any(path.glob("vmdbg-*.jar"))
    except OSError:
        return False


def resolve_vmdbg_lib(explicit: str | None) -> Path | None:
    """找 installDist 的 lib/ 目录（内含 vmdbg / core-vm jar）。找不到返回 None。

    显式来源（--vmdbg-lib / ERATW_VMDBG_LIB）**不做静默回落**：指错了就是环境错（退出码 2），
    不能拿另一处旧 install 顶替 —— 那会让「验的是哪一版 VM」变得不可知。
    """
    for label, value in (("--vmdbg-lib", explicit), ("ERATW_VMDBG_LIB", os.environ.get("ERATW_VMDBG_LIB"))):
        if value:
            path = Path(value.rstrip("*").rstrip("/\\"))
            if _is_vmdbg_lib(path):
                return path.resolve()
            print("[verify_apk_smoke] %s=%s 不是可用的 vmdbg lib 目录" % (label, value), file=sys.stderr)
            return None
    repo = Path(__file__).resolve().parent.parent  # <repo>/devtools/<this file> → <repo>
    candidates = [
        repo / "Kotera/tools/vmdbg/build/install/vmdbg/lib",   # EraPorter 内 submodule（若已构建）
        repo.parent / "Kotera/tools/vmdbg/build/install/vmdbg/lib",
        Path("C:/DSH/eratw-public/Kotera/tools/vmdbg/build/install/vmdbg/lib"),
        Path("D:/DSH/eratw-public/Kotera/tools/vmdbg/build/install/vmdbg/lib"),
    ]
    # 多个候选同时存在时报「验的是哪一版 VM」不确定（2026-12-02 lane-27 实测：submodule 里留着
    # 17:18 的旧 install、canonical 在 23:24）。口径 = 取 jar mtime 最新的那一份，并把来源与指纹
    # 打到 stderr 供报告引用；显式 --vmdbg-lib 仍不静默回落（见上）。
    found: list[tuple[float, Path]] = []
    for candidate in candidates:
        if not _is_vmdbg_lib(candidate):
            continue
        stamps = [f.stat().st_mtime for f in candidate.glob("*.jar") if f.is_file()]
        found.append((max(stamps) if stamps else 0.0, candidate))
    if not found:
        return None
    found.sort(key=lambda item: item[0], reverse=True)
    stamp, chosen = found[0]
    print(
        "[verify_apk_smoke] vmdbg lib 自动定位：%s（jar mtime %s；候选 %d 处）"
        % (chosen.resolve(), datetime.datetime.fromtimestamp(stamp).isoformat(timespec="seconds"), len(found)),
        file=sys.stderr,
    )
    return chosen.resolve()


def resolve_java(explicit: str | None) -> Path | None:
    """找 java 可执行文件（--java > JAVA_HOME > PATH > 共享根 ASCII junction）。"""
    exe = "java.exe" if os.name == "nt" else "java"
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]) / "bin" / exe)
    found = shutil.which("java")
    if found:
        candidates.append(Path(found))
    if os.name == "nt":
        candidates += [Path("C:/DSH/jdk17/bin/java.exe"), Path("D:/DSH/jdk17/bin/java.exe")]
    for candidate in candidates:
        try:
            if candidate.is_file():
                return candidate.resolve()
        except OSError:
            continue
    return None


def run_vmdbg(
    java: Path,
    lib: Path,
    erbc_dir: Path,
    game_root: Path,
    work_dir: Path,
    args: list[str],
    timeout_s: int,
    xmx: str,
    log_path: Path | None,
) -> dict:
    """跑一次 vmdbg 子命令。返回 exit/stdout/stderr/耗时（超时也折成读数，不抛异常）。"""
    cmd = [
        str(java),
        "-Xmx" + xmx,
        # Java 17 的 stdout/stderr 编码显式钉 UTF-8：判据行 ASCII 不受影响，证据段少一层乱码。
        "-Dstdout.encoding=UTF-8",
        "-Dstderr.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
        "-cp",
        str(lib / "*"),
        VMDBG_MAIN_CLASS,
        # APK 内 erbc 是出货快照，compiler-digest 必然与当前源码树不一致；豁免姿势见
        # eratw-dbg SKILL §7（对拍旧产物的唯一正解，不是绕过判据）。
        "--no-digest-check",
        "--erbc",
        str(erbc_dir),
        "--game",
        str(game_root),
        "--work",
        str(work_dir),
    ] + args
    started = time.time()
    try:
        proc = subprocess.run(cmd, capture_output=True, timeout=timeout_s)
        stdout, stdout_enc = _decode_console(proc.stdout)
        stderr, stderr_enc = _decode_console(proc.stderr)
        exit_code: int | None = proc.returncode
        timed_out = False
    except subprocess.TimeoutExpired as exc:
        stdout, stdout_enc = _decode_console(exc.stdout or b"")
        stderr, stderr_enc = _decode_console(exc.stderr or b"")
        stderr += "\n[verify_apk_smoke] TIMEOUT after %ds" % timeout_s
        exit_code = None
        timed_out = True
    elapsed_ms = int((time.time() - started) * 1000)
    if log_path is not None:
        try:
            log_path.parent.mkdir(parents=True, exist_ok=True)
            log_path.write_text(
                "cmd: " + " ".join(cmd) + "\n\n# exit=%s elapsed_ms=%d\n\n## stdout\n%s\n\n## stderr\n%s\n"
                % (exit_code, elapsed_ms, stdout, stderr),
                encoding="utf-8",
            )
        except OSError:
            pass
    return {
        "exit": exit_code,
        "stdout": stdout,
        "stderr": stderr,
        "stdout_encoding": stdout_enc,
        "stderr_encoding": stderr_enc,
        "elapsed_ms": elapsed_ms,
        "timed_out": timed_out,
    }


def _tail(text: str, limit: int = 800) -> str:
    text = text.strip()
    return text if len(text) <= limit else "…" + text[-limit:]


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------


def _load_engine_profile(game_root: Path) -> dict | None:
    path = game_root / "engine-profile.json"
    if not path.is_file():
        return None
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def _parse_package_report(game_root: Path) -> dict[str, str] | None:
    """erbc.v1/package.report = 构建期落盘的键值对账（key 空格 value）。"""
    path = game_root / "erbc.v1/package.report"
    if not path.is_file():
        return None
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    report: dict[str, str] = {}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        key, _, value = line.partition(" ")
        report[key] = value
    return report


def _check_integrity(artifacts: dict[str, dict], config: dict, report: dict[str, str] | None) -> dict:
    """对 package.report 声明的 program/config 字节读数做交叉核对（只记读数，不判红）。"""
    integrity: dict = {"package_report": report is not None}
    if report is None:
        return integrity
    declared_program = report.get("program-sha256")
    actual_program = (artifacts.get("erbc.v1/program.erbc") or {}).get("sha256")
    integrity["declared_program_sha256"] = declared_program
    integrity["actual_program_sha256"] = actual_program
    integrity["program_sha256_match"] = bool(declared_program) and declared_program == actual_program
    declared_bytes = report.get("bytes-config")
    if declared_bytes is not None and declared_bytes.isdigit():
        integrity["declared_bytes_config"] = int(declared_bytes)
        integrity["actual_bytes_config"] = config.get("bytes")
        integrity["bytes_config_match"] = int(declared_bytes) == config.get("bytes")
    return integrity


def _new_record(port_id: str, apk: Path, java: Path, lib: Path, xmx: str) -> dict:
    return {
        "schema": SCHEMA_VERSION,
        "id": port_id,
        "apk": str(apk),
        "sha256": "",
        "load_ok": False,
        "config_ok": False,
        "probe_ok": False,
        "errors": [],
        "duration_ms": 0,
        "warnings": [],
        "verdict": "FAIL",
        "config": {"status": "UNREADABLE", "source": "apk", "errors": [], "warnings": []},
        "artifacts": {},
        "erbc": None,
        "engine_profile": None,
        "load": {"control": None},
        "probe": {"ok": False, "function": None, "instructions": None, "steps": None, "attempts": []},
        "integrity": {},
        "vmdbg": {"java": str(java), "lib": str(lib), "xmx": xmx, "main": VMDBG_MAIN_CLASS},
        "temp_dir": None,
    }


def _finish(record: dict, started: float) -> dict:
    record["duration_ms"] = int((time.time() - started) * 1000)
    passed = all(record[key] for key in ("load_ok", "config_ok", "probe_ok")) and not record["errors"]
    record["verdict"] = "PASS" if passed else "FAIL"
    return record


def smoke_once(
    apk: Path,
    port_id: str,
    java: Path,
    lib: Path,
    temp_root: Path | None,
    keep_temp: bool,
    xmx: str,
    timeout_s: int,
    probe_steps: int,
    probe_tries: int,
    vmdbg_log_dir: Path | None,
) -> dict:
    """单包冒烟主流程；返回契约 §4 JSON（errors 非空即红）。"""
    started = time.time()
    record = _new_record(port_id, apk, java, lib, xmx)
    try:
        record["sha256"] = _sha256_file(apk)
    except OSError as exc:
        record["errors"].append("cannot read APK: %s" % exc)
        return _finish(record, started)

    temp_dir: Path | None = None
    try:
        temp_dir = Path(
            tempfile.mkdtemp(
                prefix="apk-smoke-%s-" % _safe_name(port_id),
                dir=str(temp_root) if temp_root else None,
            )
        )
        game_root = temp_dir / "game"
        work_dir = temp_dir / "work"
        work_dir.mkdir(parents=True, exist_ok=True)

        # 1) 抽取 VM 装载面
        try:
            record["artifacts"] = extract_assets(apk, game_root)
        except (OSError, zipfile.BadZipFile) as exc:
            record["errors"].append("APK extraction failed: %s" % exc)
            return _finish(record, started)

        # 2) config_ok
        config_path = game_root / "emuera.config"
        if config_path.is_file():
            config = parse_config_bytes(config_path.read_bytes())
        else:
            config = {
                "status": "ABSENT",
                "source": "absent",
                "bytes": 0,
                "sha256": None,
                "note": "APK has no assets/emuera.config; engine boots with factory default chain",
                "errors": [],
                "warnings": [],
            }
        record["config"] = config
        record["config_ok"] = config["status"] in ("OK", "ABSENT")
        record["errors"].extend(config.get("errors", []))
        record["warnings"].extend(config.get("warnings", []))

        # 3) 产物结构 + probe 候选（容器解析；失败不阻断 load_ok 判定）
        erbc_dir = game_root / "erbc.v1"
        program_path = erbc_dir / "program.erbc"
        meta_path = erbc_dir / "program.meta"
        table: dict | None = None
        if not program_path.is_file() or not meta_path.is_file():
            record["errors"].append("artifact incomplete: assets/erbc.v1/program.erbc or program.meta missing")
        else:
            try:
                table = parse_erbc_function_table(program_path.read_bytes())
                record["erbc"] = {
                    "format_version": table["format_version"],
                    "instructions": table["instructions"],
                    "function_count": table["function_count"],
                }
            except (OSError, ValueError, struct.error) as exc:
                record["errors"].append("program.erbc parse failed: %s" % exc)

        record["engine_profile"] = _load_engine_profile(game_root)
        record["integrity"] = _check_integrity(
            record["artifacts"], record["config"], _parse_package_report(game_root)
        )
        if record["integrity"].get("program_sha256_match") is False:
            record["warnings"].append(
                "package.report program-sha256 != actual program.erbc sha256 (artifact/report mismatch)"
            )

        # 4) load_ok：确定性阴性对照（装配链通了才会走到 NOT_FOUND）
        control = run_vmdbg(
            java,
            lib,
            erbc_dir,
            game_root,
            work_dir,
            ["call", LOAD_CONTROL_FN, "--steps", "1"],
            timeout_s,
            xmx,
            (vmdbg_log_dir / ("%s-load-control.log" % port_id)) if vmdbg_log_dir else None,
        )
        control_kv = _first_kv_block(control["stdout"])
        record["load"]["control"] = {
            "function": LOAD_CONTROL_FN,
            "expected": "NOT_FOUND (exit 2)",
            "exit": control["exit"],
            "status": control_kv.get("status"),
            "elapsed_ms": control["elapsed_ms"],
            "timed_out": control["timed_out"],
        }
        record["load_ok"] = control["exit"] == 2 and control_kv.get("status") == "NOT_FOUND"
        if not record["load_ok"]:
            record["errors"].append(
                "load control failed: expected status=NOT_FOUND/exit=2, got exit=%s status=%s "
                "(stderr tail: %s)"
                % (control["exit"], control_kv.get("status"), _tail(control["stderr"]))
            )
            return _finish(record, started)

        # 5) probe_ok：最小零形参函数，真跑语句
        if table is not None:
            excluded, sidecar_total = parse_sidecar_excluded_names(meta_path)
            if sidecar_total != table["function_count"]:
                record["warnings"].append(
                    "program.meta function records %d != erbc function table %d"
                    % (sidecar_total, table["function_count"])
                )
            candidates = select_probe_candidates(table["functions"], excluded, probe_tries)
            if not candidates:
                record["errors"].append("no zero-arity CALL-able probe candidate in program.erbc")
            for attempt_index, candidate in enumerate(candidates):
                log_path = None
                if vmdbg_log_dir:
                    log_path = vmdbg_log_dir / (
                        "%s-probe-%d-%s.log" % (port_id, attempt_index + 1, _safe_name(candidate["name"]))
                    )
                result = run_vmdbg(
                    java,
                    lib,
                    erbc_dir,
                    game_root,
                    work_dir,
                    ["call", candidate["name"], "--steps", str(probe_steps)],
                    timeout_s,
                    xmx,
                    log_path,
                )
                kv = _first_kv_block(result["stdout"])
                attempt = {
                    "function": candidate["name"],
                    "entry_pc": candidate["entry_pc"],
                    "instructions": candidate["instruction_count"],
                    "exit": result["exit"],
                    "status": kv.get("status"),
                    "steps": kv.get("steps"),
                    "elapsedMs": kv.get("elapsedMs"),
                    "message": (kv.get("message") or "")[:300] or None,
                    "elapsed_ms": result["elapsed_ms"],
                    "timed_out": result["timed_out"],
                }
                record["probe"]["attempts"].append(attempt)
                if result["exit"] == 0 and kv.get("status") == "PASS":
                    record["probe_ok"] = True
                    steps_raw = kv.get("steps") or ""
                    record["probe"].update(
                        {
                            "ok": True,
                            "function": candidate["name"],
                            "instructions": candidate["instruction_count"],
                            "steps": int(steps_raw) if steps_raw.isdigit() else steps_raw,
                        }
                    )
                    break
            if not record["probe_ok"]:
                record["errors"].append("probe failed: no candidate returned status=PASS (see probe.attempts)")
        return _finish(record, started)
    finally:
        if temp_dir is not None:
            if keep_temp:
                record["temp_dir"] = str(temp_dir)
            else:
                shutil.rmtree(temp_dir, ignore_errors=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="APK 统一 vmdbg 冒烟验证（契约 §4 实现；load_ok/config_ok/probe_ok 三判据）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="退出码：0 pass / 1 冒烟红 / 2 用法或环境错误（APK/vmdbg/Java 不可用）",
    )
    parser.add_argument("--apk", required=True, help="待验 APK 路径（只读）")
    parser.add_argument("--json-out", help="JSON 输出路径（契约 §4 调用必给；不给则只打 stdout）")
    parser.add_argument("--id", help="port id（缺省 = APK 父目录名，如 out/akumamaid/x.apk → akumamaid）")
    parser.add_argument("--java", help="java 可执行文件（缺省 JAVA_HOME/bin/java > PATH > C:/DSH/jdk17）")
    parser.add_argument("--vmdbg-lib", help="vmdbg installDist 的 lib/ 目录（缺省自动定位；或 env ERATW_VMDBG_LIB）")
    parser.add_argument("--xmx", default="4g", help="vmdbg JVM 堆上限（缺省 4g；>150 MB 产物建议 6g）")
    parser.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT_S,
                        help="单次 vmdbg 墙钟上限秒（缺省 %d）" % DEFAULT_TIMEOUT_S)
    parser.add_argument("--probe-steps", type=int, default=DEFAULT_PROBE_STEPS,
                        help="probe 步数闸（缺省 %d）" % DEFAULT_PROBE_STEPS)
    parser.add_argument("--probe-tries", type=int, default=DEFAULT_PROBE_TRIES,
                        help="probe 候选上限（缺省 %d）" % DEFAULT_PROBE_TRIES)
    parser.add_argument("--temp-root", help="临时目录根（缺省系统临时目录）")
    parser.add_argument("--keep-temp", action="store_true", help="保留解出的游戏根与 work 目录（排障用）")
    parser.add_argument("--vmdbg-log-dir", help="每次 vmdbg 的完整 stdout/stderr 落盘到该目录（取证用）")
    parser.add_argument("--quiet", action="store_true", help="不打 stderr 进度行")
    args = parser.parse_args(argv)

    def progress(message: str) -> None:
        if not args.quiet:
            print("[verify_apk_smoke] " + message, file=sys.stderr)

    apk = Path(args.apk)
    if not apk.is_file():
        print("[verify_apk_smoke] APK not found: %s" % apk, file=sys.stderr)
        return 2
    java = resolve_java(args.java)
    if java is None:
        print("[verify_apk_smoke] java not found (set --java / JAVA_HOME)", file=sys.stderr)
        return 2
    lib = resolve_vmdbg_lib(args.vmdbg_lib)
    if lib is None:
        print(
            "[verify_apk_smoke] vmdbg install lib not found. Build it first:\n"
            "  cd <Kotera> && JAVA_HOME=C:/DSH/jdk17 GRADLE_USER_HOME=C:/DSH/gradle-home "
            "./gradlew --configure-on-demand :tools:vmdbg:installDist\n"
            "then pass --vmdbg-lib <Kotera>/tools/vmdbg/build/install/vmdbg/lib",
            file=sys.stderr,
        )
        return 2

    port_id = args.id or apk.parent.name or apk.stem
    vmdbg_log_dir = Path(args.vmdbg_log_dir) if args.vmdbg_log_dir else None
    progress("apk=%s id=%s java=%s lib=%s" % (apk, port_id, java, lib))
    try:
        record = smoke_once(
            apk=apk,
            port_id=port_id,
            java=java,
            lib=lib,
            temp_root=Path(args.temp_root) if args.temp_root else None,
            keep_temp=args.keep_temp,
            xmx=args.xmx,
            timeout_s=args.timeout,
            probe_steps=args.probe_steps,
            probe_tries=args.probe_tries,
            vmdbg_log_dir=vmdbg_log_dir,
        )
    except Exception as exc:  # noqa: BLE001 - 验证工具必须永远产出契约 JSON，而不是把 traceback 丢给流水线
        record = _new_record(port_id, apk, java, lib, args.xmx)
        record["errors"].append("internal error: %s: %s" % (type(exc).__name__, exc))
        record = _finish(record, time.time())
    text = json.dumps(record, ensure_ascii=False, indent=1)
    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(text + "\n", encoding="utf-8")
        progress("json -> %s" % out_path)
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except (AttributeError, ValueError):
        pass
    print(text)
    progress(
        "verdict=%s load_ok=%s config_ok=%s probe_ok=%s duration_ms=%d"
        % (
            record["verdict"],
            record["load_ok"],
            record["config_ok"],
            record["probe_ok"],
            record["duration_ms"],
        )
    )
    return 0 if record["verdict"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
