#!/usr/bin/env python3
r"""端口兼容校验器：ports/<id>/compat.yaml（schema v1）+ 契约 §2 六条不变量 + inv7 包身份闸。

一条命令回答「这个 port 的兼容声明是否自洽、它的补丁/降级/冒烟证据是否属实」：

    python batch/validate_port.py --port akumamaid        # 单个（可逗号分隔多个）
    python batch/validate_port.py --all                  # games.tsv 里全部 port
    python batch/validate_port.py --all --json-out x.json
    python batch/validate_port.py --all --strict         # WARN 升 FAIL（收口最终闸）

退出码：0 = 没有 FAIL（WARN 依 --strict 决定是否算失败）；1 = 有 FAIL；2 = 参数/环境错误。

七条不变量（inv1..inv6 判据都落在 COMPAT-ARCH-CONTRACT.md §2 原文上；
inv7 是 2026-12-10 补的「包身份」闸，起因见 §7 说明）：

1) inv1-engine    engine.profile 在已知档位表，且与**实际出包印章**一致
                  （权威顺序：out/<id>/build-result.json.engine_profile → APK 内
                  assets/engine-profile.json → out/MANIFEST.tsv；都无证据才退回
                  ports/<id>/engine.config.json）。engine.config.json 与声明不一致
                  但有印章证据 ⇒ WARN（陈旧，不红）——这是 lead 2026-12-01 裁定的口径。
2) inv2-patches   每份补丁对 pristine 语料 fuzz=0 可应用，且只改 compat.yaml 声明的
                  files（多、少、改名都判错）；另做「反向应用逐字节还原 pristine」往返检查。
3) inv3-patch-meta 每份补丁有 reason +（anchor 或 TODO(verify)），scope 合法。
4) inv4-allowlist allowlist 条目与当次编译失败集合逐条相等：优先用随包 APK 内
                  assets/erbc.v1/manifest.txt 的 degraded 条目集合比对（真源），
                  没有 APK 时退回 out/<id>/build.log 的 erbcc 兼容档读数；
                  strict 档（无 allowlist）必须为空。
5) inv5-pristine  原语料哈希前后不变：本次校验开始/结束各算一次语料树指纹（必须相等），
                  并与出包记录（build-result.json.source_corpus_sha256）对账。
                  旧包没记录 ⇒ WARN「重出后闭合」（--strict 升 FAIL）。
6) inv6-smoke     verification.smoke=required 时必须有冒烟 pass 证据（契约 §4 的
                  verify_apk_smoke.py 产物，落在 out/<id>/verify-smoke.json 等）；
                  无证据 = WARN pending（lane-24 未落地/未重出），有证据但失败 = FAIL。
                  默认空 manifest（无 compat.yaml）不要求冒烟（向后兼容）。
7) inv7-package-identity
                  port 有 APK 时，用 aapt2 读 APK 的 package name，与
                  ports/<id>/profile.json 的 applicationId 比对：不一致 = FAIL
                  （点名两侧值与 APK 文件名）；另与 batch/games.tsv 的
                  application_id 列比对，不一致也 FAIL（触发它的事实：eraqueenaplus
                  的 APK 实测 com.eraporter.eraqueena，旧清单写 …plus 未被任何不变量拦住）。
                  profile 缺 applicationId = SKIP；out/<id>/ 无 APK = SKIP（都不是红）；
                  aapt2 / JAVA_HOME 不可用 = WARN（不判红，工具链修好后重跑）。

输出每 port 一行一判据（PASS/FAIL/WARN/SKIP），末行给汇总与退出码；--json-out 另落机器可读。
只读：不写 ports/、不写 out/、不跑 gradle（补丁只在内存里对 pristine 预演）。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import compat_model as cm  # noqa: E402  同目录：兼容声明唯一语义层

CHECK_ORDER = ("inv0-manifest", "inv1-engine", "inv2-patches", "inv3-patch-meta",
               "inv4-allowlist", "inv5-pristine", "inv6-smoke",
               "inv7-package-identity")
STATUS_RANK = {"PASS": 0, "SKIP": 1, "WARN": 2, "FAIL": 3}
APK_MANIFEST_ENTRY = "assets/erbc.v1/manifest.txt"
APK_ENGINE_PROFILE_ENTRY = "assets/engine-profile.json"
PROFILE_NAME = "profile.json"
INV7 = "inv7-package-identity"
AAPT2_FALLBACK = Path(r"C:\DSH\android-sdk\build-tools\35.0.0\aapt2.exe")
JAVA_HOME_FALLBACK = r"C:\DSH\jdk17"
APK_PACKAGE_RE = re.compile(r"^package: name='([^']+)'", re.MULTILINE)
_APK_PACKAGE_CACHE = {}


# ------------------------------------------------------------------ 结果模型

@dataclass
class CheckRow:
    check: str
    status: str  # PASS / FAIL / WARN / SKIP
    detail: str = ""


@dataclass
class PortDigests:
    before: cm.CorpusDigest | None = None
    after: cm.CorpusDigest | None = None
    recorded: str = ""
    error: str = ""


@dataclass
class PortReport:
    id: str
    declared: bool = False
    manifest_errors: tuple = ()
    rows: list = field(default_factory=list)
    warnings: tuple = ()
    digests: PortDigests = field(default_factory=PortDigests)

    def add(self, check: str, status: str, detail: str = "") -> None:
        self.rows.append(CheckRow(check, status, detail))

    def worst(self) -> str:
        worst = "PASS"
        for row in self.rows:
            if STATUS_RANK.get(row.status, 3) > STATUS_RANK.get(worst, 0):
                worst = row.status
        return worst

    def counts(self) -> dict:
        out = {status: 0 for status in STATUS_RANK}
        for row in self.rows:
            out[row.status] = out.get(row.status, 0) + 1
        return out

    def status_after_strict(self, strict: bool) -> str:
        status = self.worst()
        if strict and status == "WARN":
            return "FAIL"
        return status


# ------------------------------------------------------------------ 证据读取（只读）

def newest_apk(out_dir: Path) -> Path | None:
    """out/<id>/ 下最新的 APK；build-result.json 指向的实物优先。"""
    result = read_build_result(out_dir)
    apk_raw = str(result.get("apk") or "").strip()
    if apk_raw:
        candidate = Path(apk_raw)
        if candidate.is_file():
            return candidate
    candidates = [p for p in out_dir.glob("*.apk") if not p.name.startswith(".")]
    if not candidates:
        return None
    return max(candidates, key=lambda p: p.stat().st_mtime)


def read_build_result(out_dir: Path) -> dict:
    path = out_dir / cm.BUILD_RESULT_NAME
    if not path.is_file():
        return {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}
    return raw if isinstance(raw, dict) else {}


def read_apk_manifest(apk: Path) -> tuple:
    """读 APK 内 assets/erbc.v1/manifest.txt -> (text, error)。"""
    try:
        with zipfile.ZipFile(apk) as archive:
            try:
                raw = archive.read(APK_MANIFEST_ENTRY)
            except KeyError:
                return None, "APK 内没有 %s" % APK_MANIFEST_ENTRY
    except (zipfile.BadZipFile, OSError) as exc:
        return None, "读 APK 失败：%s" % exc
    return raw.decode("utf-8", "replace"), ""


def parse_degraded_entries(manifest_text: str) -> tuple:
    """manifest.txt -> (degraded-slices 计数或 None, 条目集合, error)。"""
    if manifest_text is None:
        return None, set(), "无 manifest"
    declared_count = None
    entries = set()
    for line in manifest_text.splitlines():
        if line.startswith("degraded-slices "):
            token = line[len("degraded-slices "):].strip()
            try:
                declared_count = int(token.split()[0])
            except (IndexError, ValueError):
                return None, set(), "degraded-slices 行不合法：%r" % line
        elif line.startswith("degraded "):
            rest = line[len("degraded "):].strip()
            if rest:
                entries.add(rest.split()[0].replace("\\", "/"))
    return declared_count, entries, ""


def read_apk_engine_profile(apk: Path) -> str:
    try:
        with zipfile.ZipFile(apk) as archive:
            raw = archive.read(APK_ENGINE_PROFILE_ENTRY)
        payload = json.loads(raw.decode("utf-8", "replace"))
    except (KeyError, zipfile.BadZipFile, OSError, json.JSONDecodeError):
        return ""
    return str(payload.get("profile") or "") if isinstance(payload, dict) else ""


def read_manifest_tsv_profile(repo: Path, port_id: str) -> str:
    path = repo / "out" / "MANIFEST.tsv"
    if not path.is_file():
        return ""
    try:
        lines = [ln for ln in path.read_text(encoding="utf-8").splitlines() if ln.strip()]
    except OSError:
        return ""
    if not lines:
        return ""
    header = lines[0].split("\t")
    try:
        id_index = header.index("id")
        profile_index = header.index("engine_profile")
    except ValueError:
        return ""
    for line in lines[1:]:
        parts = line.split("\t")
        if len(parts) != len(header):
            continue
        if parts[id_index] == port_id:
            return parts[profile_index].strip()
    return ""


def parse_build_log(out_dir: Path) -> dict:
    """从 out/<id>/build.log 抠兼容档读数（无 APK 时的退路证据）。"""
    path = out_dir / "build.log"
    info = {"found": False, "expected_count": None, "unexpected": False,
            "stale": False, "source_missing": False, "strict_zero_failed": False}
    if not path.is_file():
        return info
    info["found"] = True
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return info
    for line in text.splitlines():
        if "[erbcc] 兼容档：" in line and "条预期内失败" in line:
            token = line.split("兼容档：", 1)[1].split("条", 1)[0].strip()
            try:
                info["expected_count"] = int(token)
            except ValueError:
                pass
        if "容错清单外的失败" in line:
            info["unexpected"] = True
        if "容错清单已过期" in line:
            info["stale"] = True
        if "容错清单的源文件不在语料根" in line:
            info["source_missing"] = True
        if "[erbcc] 兼容档：清单 0 条在册" in line:
            info["strict_zero_failed"] = True
    return info


# ------------------------------------------------------------------ inv1 engine

def check_inv1_engine(repo: Path, manifest: cm.PortManifest,
                      out_dir: Path) -> list:
    rows = []
    profile = manifest.engine.profile
    if not manifest.declared:
        if profile:
            rows.append(CheckRow("inv1-engine", "SKIP",
                                 "legacy 默认 manifest（无 compat.yaml）：未声明档位；"
                                 "engine.config.json -> %s" % profile))
        else:
            rows.append(CheckRow("inv1-engine", "SKIP",
                                 "legacy 默认 manifest（无 compat.yaml）：未声明档位，"
                                 "engine.config.json 也反推不出已知档位"))
        return rows
    if profile not in cm.ENGINE_PROFILES:
        rows.append(CheckRow("inv1-engine", "FAIL",
                             "engine.profile=%r 不在已知档位表 %s"
                             % (profile, sorted(cm.ENGINE_PROFILES))))
        return rows
    # 印章证据（权威顺序）
    stamp, stamp_source = "", ""
    result = read_build_result(out_dir)
    if str(result.get("engine_profile") or "").strip():
        stamp = str(result["engine_profile"]).strip()
        stamp_source = "out/%s/build-result.json" % manifest.id
    if not stamp:
        apk = newest_apk(out_dir)
        if apk is not None:
            apk_profile = read_apk_engine_profile(apk)
            if apk_profile:
                stamp = apk_profile
                stamp_source = "APK 内 %s（%s）" % (APK_ENGINE_PROFILE_ENTRY, apk.name)
    if not stamp:
        tsv_profile = read_manifest_tsv_profile(repo, manifest.id)
        if tsv_profile:
            stamp = tsv_profile
            stamp_source = "out/MANIFEST.tsv"
    config, config_error = cm.read_engine_config(repo / "ports" / manifest.id)
    config_profile = cm.profile_of_engine_config(config)
    targets, targets_error = cm.read_engine_targets(repo)
    problems = []
    notes = []
    if stamp:
        if stamp == profile:
            notes.append("印章 %s（%s）" % (stamp, stamp_source))
        else:
            problems.append("engine.profile=%r 与实际出包印章 %r（%s）不一致"
                            % (profile, stamp, stamp_source))
    else:
        notes.append("无出包印章证据，按 engine.config.json 核对")
        if config_error:
            problems.append("无印章证据且 %s" % config_error)
        elif config_profile != profile:
            problems.append("engine.profile=%r 与 engine.config.json 反推的 %r 不一致"
                            % (profile, config_profile or "<未知>"))
        else:
            notes.append("engine.config.json 一致")
    if stamp:
        if config_error:
            notes.append("engine.config.json：%s（不阻断）" % config_error)
        elif config_profile != profile:
            notes.append("engine.config.json 陈旧（%r，实际印章 %r）：WARN 不阻断"
                         % (config_profile or "<未知>", stamp))
        else:
            notes.append("engine.config.json 一致")
    if targets_error:
        notes.append("specs 档位表交叉核对跳过（%s）" % targets_error)
    else:
        target = targets.get(profile)
        if target is None:
            problems.append("Kotera/specs 的 targets 段没有 %r（档位表漂移）" % profile)
        elif str(target.get("engine") or "") != cm.ENGINE_PROFILES[profile]["engine"]:
            problems.append("Kotera/specs targets[%r].engine=%r 与 ENGINE_PROFILES 的 %r 不一致"
                            % (profile, target.get("engine"),
                               cm.ENGINE_PROFILES[profile]["engine"]))
        else:
            notes.append("specs targets 一致")
    if problems:
        rows.append(CheckRow("inv1-engine", "FAIL", "；".join(problems)))
    elif any("陈旧" in note for note in notes):
        rows.append(CheckRow("inv1-engine", "WARN", "；".join(notes)))
    else:
        rows.append(CheckRow("inv1-engine", "PASS", "；".join(notes)))
    return rows


# ------------------------------------------------------------------ inv2 / inv3 补丁

def check_inv2_patches(corpus_root: Path | None, manifest: cm.PortManifest) -> list:
    if not manifest.patches:
        if manifest.declared:
            return [CheckRow("inv2-patches", "PASS", "compat.patches 为空（无声明补丁）")]
        return [CheckRow("inv2-patches", "SKIP", "legacy 默认 manifest：不应用补丁")]
    if corpus_root is None or not corpus_root.is_dir():
        return [CheckRow("inv2-patches", "FAIL", "语料根不存在：%s" % corpus_root)]
    rows = []
    for spec in manifest.patches:
        if spec.path is None:
            rows.append(CheckRow("inv2-patches", "FAIL", "%s 没有解析到磁盘路径" % spec.name))
            continue
        preview = cm.verify_patch_on_pristine(corpus_root, spec.path, spec.files)
        if preview.ok:
            rows.append(CheckRow(
                "inv2-patches", "PASS",
                "%s：fuzz=0 可应用、只改声明文件 %d 个、反向可还原 pristine"
                % (spec.name, len(preview.changes))))
        else:
            rows.append(CheckRow("inv2-patches", "FAIL",
                                 "%s：%s" % (spec.name, "；".join(preview.errors))))
    return rows


def check_inv3_patch_meta(manifest: cm.PortManifest) -> list:
    if not manifest.patches:
        if manifest.declared:
            return [CheckRow("inv3-patch-meta", "PASS", "compat.patches 为空（无声明补丁）")]
        return [CheckRow("inv3-patch-meta", "SKIP", "legacy 默认 manifest：无补丁声明")]
    rows = []
    for spec in manifest.patches:
        problems = []
        notes = []
        if not spec.reason.strip():
            problems.append("缺 reason")
        if not spec.anchor.strip():
            problems.append("缺 anchor（契约要求 文件:行号，或显式写 TODO(verify)）")
        elif "TODO(verify)" in spec.anchor:
            notes.append("anchor=TODO(verify)（已登记待验证）")
        elif not _anchor_has_line(spec.anchor):
            problems.append("anchor 没带行号也没写 TODO(verify)：%r" % spec.anchor)
        if spec.scope not in cm.PATCH_SCOPES:
            problems.append("scope=%r 不在 %s" % (spec.scope, list(cm.PATCH_SCOPES)))
        if spec.expected_removed_failures is None:
            notes.append("未声明 expected_removed_failures（可选）")
        if problems:
            rows.append(CheckRow("inv3-patch-meta", "FAIL",
                                 "%s：%s" % (spec.name, "；".join(problems))))
        else:
            rows.append(CheckRow("inv3-patch-meta", "PASS",
                                 "%s：reason+anchor 齐全、scope=%s%s"
                                 % (spec.name, spec.scope,
                                    ("；" + "；".join(notes)) if notes else "")))
    return rows


def _anchor_has_line(anchor: str) -> bool:
    import re

    return re.search(r":\s*\d+", anchor) is not None


# ------------------------------------------------------------------ inv4 allowlist

def check_inv4_allowlist(manifest: cm.PortManifest, out_dir: Path) -> list:
    allowlist_path = manifest.allowlist.path
    entries = cm.allowlist_entries(allowlist_path)
    apk = newest_apk(out_dir)
    apk_manifest_text = None
    apk_error = ""
    apk_count = None
    apk_entries = set()
    if apk is not None:
        apk_manifest_text, apk_error = read_apk_manifest(apk)
        if apk_manifest_text is not None:
            apk_count, apk_entries, parse_error = parse_degraded_entries(apk_manifest_text)
            if parse_error:
                apk_manifest_text = None
                apk_error = parse_error
    build_log = parse_build_log(out_dir)
    rows = []
    if allowlist_path is not None:
        if not entries:
            rows.append(CheckRow("inv4-allowlist", "WARN",
                                 "%s 在册但 0 条有效条目（strict 意图的话请删掉该文件）"
                                 % manifest.allowlist.file))
        expected_count = len(entries)
        if apk_manifest_text is not None:
            actual = apk_entries
            missing = sorted(set(entries) - actual)
            extra = sorted(actual - set(entries))
            manifest_count_ok = (apk_count == expected_count) if apk_count is not None else True
            if not missing and not extra and manifest_count_ok:
                rows.append(CheckRow(
                    "inv4-allowlist", "PASS",
                    "allowlist %d 条 == APK manifest degraded %d 条（%s）"
                    % (expected_count, len(actual), apk.name if apk else "?")))
            else:
                parts = []
                if missing:
                    parts.append("APK 里缺 %d 条：%s" % (len(missing), missing[:5]))
                if extra:
                    parts.append("APK 里多 %d 条：%s" % (len(extra), extra[:5]))
                if not manifest_count_ok:
                    parts.append("degraded-slices 计数 %r != allowlist %d"
                                 % (apk_count, expected_count))
                rows.append(CheckRow("inv4-allowlist", "FAIL", "；".join(parts)))
        elif build_log["found"]:
            problems = []
            if build_log["expected_count"] is None:
                problems.append("build.log 里没有 erbcc 兼容档读数")
            elif build_log["expected_count"] != expected_count:
                problems.append("build.log 预期内失败 %d 条 != allowlist %d 条"
                                % (build_log["expected_count"], expected_count))
            if build_log["unexpected"]:
                problems.append("build.log 报告容错清单外的失败")
            if build_log["stale"]:
                problems.append("build.log 报告容错清单已过期")
            if build_log["source_missing"]:
                problems.append("build.log 报告容错清单源文件不在语料根")
            if problems:
                rows.append(CheckRow("inv4-allowlist", "FAIL", "；".join(problems)))
            else:
                rows.append(CheckRow(
                    "inv4-allowlist", "PASS",
                    "allowlist %d 条 == build.log 预期内失败 %d 条（无 APK 证据，用日志退路）"
                    % (expected_count, build_log["expected_count"])))
        else:
            status = "WARN" if not manifest.declared else "FAIL"
            rows.append(CheckRow(
                "inv4-allowlist", status,
                "无编译证据（out/%s 无 APK、无 build.log）：allowlist %d 条未与失败集合对账%s"
                % (manifest.id, expected_count,
                   "（从未按新流水线出包，重出后闭合）" if status == "WARN" else "")))
        return rows
    # strict：必须为空
    result = read_build_result(out_dir)
    if apk_manifest_text is not None:
        if apk_entries or (apk_count or 0) > 0:
            rows.append(CheckRow(
                "inv4-allowlist", "FAIL",
                "strict 档（无 allowlist）却随包带 %d 条 degraded 切片：%s"
                % (len(apk_entries), sorted(apk_entries)[:5])))
        else:
            rows.append(CheckRow("inv4-allowlist", "PASS",
                                 "strict 档：APK manifest 无 degraded-slices 段（%s）"
                                 % (apk.name if apk else "?")))
        return rows
    degraded_recorded = result.get("degraded_slices")
    if isinstance(degraded_recorded, int) and degraded_recorded > 0:
        rows.append(CheckRow("inv4-allowlist", "FAIL",
                             "strict 档但 build-result.json 记录 degraded_slices=%d"
                             % degraded_recorded))
        return rows
    if build_log["found"]:
        if build_log["unexpected"] or build_log["stale"]:
            rows.append(CheckRow("inv4-allowlist", "FAIL",
                                 "strict 档但 build.log 报告容错清单异常"))
        else:
            rows.append(CheckRow("inv4-allowlist", "PASS",
                                 "strict 档：build.log 无容错档读数、无清单外失败"))
        return rows
    status = "WARN" if not manifest.declared else "WARN"
    rows.append(CheckRow(
        "inv4-allowlist", status,
        "strict 档无编译证据（out/%s 无 APK、无 build.log）：未出包则无从对账%s"
        % (manifest.id, "（legacy 默认 manifest）" if not manifest.declared else "")))
    return rows


# ------------------------------------------------------------------ inv5 pristine 哈希

def check_inv5_pristine(manifest: cm.PortManifest, out_dir: Path,
                        digests: PortDigests) -> list:
    rows = []
    if digests.error:
        rows.append(CheckRow("inv5-pristine", "FAIL", digests.error))
        return rows
    before, after = digests.before, digests.after
    if before is None or after is None:
        rows.append(CheckRow("inv5-pristine", "FAIL", "语料指纹没有采到（内部错误）"))
        return rows
    if before.sha256 != after.sha256:
        rows.append(CheckRow(
            "inv5-pristine", "FAIL",
            "原语料在本次校验期间被改动：%s -> %s（%d/%d 文件）"
            % (before.sha256[:12], after.sha256[:12], before.files, after.files)))
        return rows
    same_note = "校验前后一致 %s（%d 文件 / %d 字节）" % (
        before.sha256[:12], before.files, before.bytes)
    result = read_build_result(out_dir)
    recorded = str(result.get("source_corpus_sha256") or "").strip().lower()
    digests.recorded = recorded
    if not recorded:
        status = "WARN"
        rows.append(CheckRow(
            "inv5-pristine", status,
            "%s；出包未记录源哈希（旧包/未按新流水线重出，重出后闭合）" % same_note))
        return rows
    if recorded == before.sha256:
        rows.append(CheckRow("inv5-pristine", "PASS",
                             "%s；与出包记录 source_corpus_sha256%s… 一致"
                             % (same_note, recorded[:12])))
    else:
        rows.append(CheckRow(
            "inv5-pristine", "FAIL",
            "原语料哈希与出包记录不一致：记录 %s… 当前 %s…（出包后原语料被改动，"
            "或记录来自别的语料根）" % (recorded[:12], before.sha256[:12])))
    return rows


# ------------------------------------------------------------------ inv6 smoke

def check_inv6_smoke(repo: Path, manifest: cm.PortManifest, out_dir: Path) -> list:
    result = read_build_result(out_dir)
    expected_sha = str(result.get("sha256") or "").strip().lower()
    evidence = cm.find_smoke_evidence(out_dir, expected_sha)
    required = manifest.verification.smoke == "required"
    harness = cm.verifier_script(repo)
    if evidence.status == "pass":
        return [CheckRow("inv6-smoke", "PASS", evidence.detail)]
    if evidence.status in ("fail", "malformed"):
        status = "FAIL" if required else "WARN"
        return [CheckRow("inv6-smoke", status,
                         "冒烟证据不合格：%s（%s）" % (evidence.detail, evidence.path))]
    if not required:
        return [CheckRow("inv6-smoke", "SKIP",
                         "verification.smoke=optional：不要求冒烟证据（%s）" % evidence.detail)]
    hint = ("devtools/verify_apk_smoke.py 已存在（lane-24）" if harness is not None
            else "devtools/verify_apk_smoke.py 未落地（lane-24 预留），且本波未重出")
    return [CheckRow("inv6-smoke", "WARN",
                     "smoke=required 但无冒烟证据：pending（%s）；%s" % (hint, evidence.detail))]


# ------------------------------------------------------------------ inv7 包身份

def resolve_aapt2() -> Path | None:
    """aapt2 位置：环境变量 AAPT2 → ANDROID_HOME/ANDROID_SDK_ROOT 的 build-tools → 本机缺省。"""
    candidates = []
    raw = os.environ.get("AAPT2", "").strip()
    if raw:
        candidates.append(Path(raw))
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        base = os.environ.get(key, "").strip()
        if not base:
            continue
        build_tools = Path(base) / "build-tools"
        try:
            versions = sorted((p for p in build_tools.iterdir() if p.is_dir()),
                              key=lambda p: p.name, reverse=True)
        except OSError:
            versions = []
        candidates.extend(version / "aapt2.exe" for version in versions)
    candidates.append(AAPT2_FALLBACK)
    for candidate in candidates:
        try:
            if candidate.is_file():
                return candidate
        except OSError:
            continue
    return None


def resolve_java_home() -> str:
    raw = os.environ.get("JAVA_HOME", "").strip()
    if raw and Path(raw).is_dir():
        return raw
    return JAVA_HOME_FALLBACK if Path(JAVA_HOME_FALLBACK).is_dir() else ""


def read_apk_package(apk: Path) -> tuple:
    """aapt2 dump badging -> (package name, error)；读成功的包名按 (路径, mtime, 大小) 缓存。"""
    try:
        stat = apk.stat()
    except OSError as exc:
        return "", "读 APK 失败：%s" % exc
    key = (str(apk), stat.st_mtime_ns, stat.st_size)
    cached = _APK_PACKAGE_CACHE.get(key)
    if cached is not None:
        return cached
    aapt2 = resolve_aapt2()
    if aapt2 is None:
        return "", "找不到 aapt2（设 AAPT2 或 ANDROID_HOME/build-tools）"
    env = dict(os.environ)
    java_home = resolve_java_home()
    if java_home:
        env["JAVA_HOME"] = java_home
    try:
        proc = subprocess.run([str(aapt2), "dump", "badging", str(apk)],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              timeout=180, env=env)
    except (OSError, subprocess.SubprocessError) as exc:
        return "", "aapt2 调用失败：%s" % exc
    text = proc.stdout.decode("utf-8", "replace")
    match = APK_PACKAGE_RE.search(text)
    if match is None:
        stderr = proc.stderr.decode("utf-8", "replace").strip()
        return "", ("aapt2 读不出 package name（exit %d）：%s"
                    % (proc.returncode, (stderr or text.strip())[:200]))
    result = (match.group(1).strip(), "")
    _APK_PACKAGE_CACHE[key] = result
    return result


def read_profile_application_id(repo: Path, port_id: str) -> tuple:
    path = repo / "ports" / port_id / PROFILE_NAME
    if not path.is_file():
        return "", "ports/%s/%s 不存在" % (port_id, PROFILE_NAME)
    try:
        payload = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, json.JSONDecodeError) as exc:
        return "", "ports/%s/%s 解析失败：%s" % (port_id, PROFILE_NAME, exc)
    value = str(payload.get("applicationId") or "").strip() if isinstance(payload, dict) else ""
    if not value:
        return "", "ports/%s/%s 缺 applicationId" % (port_id, PROFILE_NAME)
    return value, ""


def judge_package_identity(port_id: str, apk_name: str, apk_package: str,
                           profile_app_id: str, tsv_app_id: str,
                           apk_error: str = "") -> tuple:
    """inv7 判据本体（纯函数；batch/selftest_compat.py 直接拿它对账）-> (status, detail)。"""
    if not profile_app_id:
        return "SKIP", "profile.json 缺 applicationId：包身份无从比对（不是红）"
    if not apk_package:
        return "WARN", ("APK %s 的包名读不出来（%s）：不判红，工具链修好后重跑"
                        % (apk_name or "?", apk_error or "aapt2 无输出"))
    problems = []
    if apk_package != profile_app_id:
        problems.append("APK %s 实测 package=%s != ports/%s/%s applicationId=%s"
                        % (apk_name or "?", apk_package, port_id, PROFILE_NAME, profile_app_id))
    tsv = (tsv_app_id or "").strip()
    if tsv and tsv != profile_app_id:
        problems.append("batch/games.tsv application_id=%s != %s applicationId=%s"
                        % (tsv, PROFILE_NAME, profile_app_id))
    if problems:
        return "FAIL", "；".join(problems) + "（包名以 profile.json/APK 实测为准）"
    notes = ["APK %s package=%s == %s applicationId"
             % (apk_name or "?", apk_package, PROFILE_NAME)]
    notes.append("games.tsv application_id 一致" if tsv
                 else "games.tsv 无 application_id 记录（不阻断）")
    return "PASS", "；".join(notes)


def check_inv7_package_identity(repo: Path, port_id: str, out_dir: Path,
                                tsv_app_id: str = "") -> list:
    """inv7：port 有 APK 就核对「APK 实测包名 / profile.json / games.tsv」三处一致。"""
    apk = newest_apk(out_dir)
    if apk is None:
        return [CheckRow(INV7, "SKIP",
                         "out/%s 无 APK：没有包身份实物可比对（不是红）" % port_id)]
    profile_app_id, profile_error = read_profile_application_id(repo, port_id)
    if not profile_app_id:
        return [CheckRow(INV7, "SKIP", "%s：包身份无从比对（不是红）" % profile_error)]
    apk_package, apk_error = read_apk_package(apk)
    status, detail = judge_package_identity(port_id, apk.name, apk_package,
                                           profile_app_id, tsv_app_id, apk_error)
    return [CheckRow(INV7, status, detail)]


# ------------------------------------------------------------------ 单 port 校验

def validate_one(repo: Path, row: cm.GameRow | None, port_id: str,
                 game_root: Path | None) -> PortReport:
    report = PortReport(id=port_id)
    try:
        manifest = cm.load_port_manifest(repo, port_id)
    except cm.CompatError as exc:
        report.manifest_errors = (str(exc),)
        report.add("inv0-manifest", "FAIL", str(exc))
        return report
    report.declared = manifest.declared
    report.warnings = manifest.warnings
    if manifest.declared:
        report.add("inv0-manifest", "PASS",
                   "%s（schema %d，声明补层 %d / 补丁 %d / allowlist %s / smoke=%s）"
                   % (manifest.manifest_path, manifest.schema, len(manifest.erb.names),
                      len(manifest.patches), manifest.allowlist.file or "<strict>",
                      manifest.verification.smoke))
    else:
        legacy_bits = []
        if manifest.erb.names:
            legacy_bits.append("补层 %d 个（旧目录扫描）" % len(manifest.erb.names))
        if manifest.allowlist.file:
            legacy_bits.append("allowlist %s" % manifest.allowlist.file)
        report.add("inv0-manifest", "SKIP",
                   "缺 compat.yaml ⇒ 默认空 manifest（向后兼容）%s"
                   % (("；" + "；".join(legacy_bits)) if legacy_bits else ""))
    out_dir = repo / "out" / port_id
    corpus_root = (game_root / "ERB") if game_root is not None else None
    # inv5 要先采样「校验前」指纹，再跑会产生读取/预演的检查。
    if corpus_root is not None and corpus_root.is_dir():
        try:
            report.digests.before = cm.corpus_digest(corpus_root)
        except cm.CompatError as exc:
            report.digests.error = "语料指纹采样失败：%s" % exc
    elif game_root is not None:
        report.digests.error = "语料根不存在：%s" % corpus_root
    report.rows.extend(check_inv1_engine(repo, manifest, out_dir))
    report.rows.extend(check_inv2_patches(corpus_root, manifest))
    report.rows.extend(check_inv3_patch_meta(manifest))
    report.rows.extend(check_inv4_allowlist(manifest, out_dir))
    if corpus_root is not None and corpus_root.is_dir():
        try:
            report.digests.after = cm.corpus_digest(corpus_root)
        except cm.CompatError as exc:
            report.digests.error = report.digests.error or ("语料指纹复采失败：%s" % exc)
    report.rows.extend(check_inv5_pristine(manifest, out_dir, report.digests))
    report.rows.extend(check_inv6_smoke(repo, manifest, out_dir))
    tsv_app_id = row.application_id if row is not None else ""
    report.rows.extend(check_inv7_package_identity(repo, port_id, out_dir, tsv_app_id))
    return report


# ------------------------------------------------------------------ 输出

def print_report(report: PortReport, strict: bool) -> None:
    kind = "compat.yaml 已声明" if report.declared else "legacy（无 compat.yaml）"
    print("[%s] %s" % (report.id, kind))
    for warning in report.warnings:
        print("  [WARN] %-7s %s" % ("manifest", warning))
    for row in report.rows:
        print("  [%-4s] %-15s %s" % (row.status, row.check, row.detail))
    counts = report.counts()
    status = report.status_after_strict(strict)
    print("  结论：%s（PASS %d / FAIL %d / WARN %d / SKIP %d）%s"
          % (status, counts.get("PASS", 0), counts.get("FAIL", 0),
             counts.get("WARN", 0), counts.get("SKIP", 0),
             "；--strict 生效" if strict else ""))


def report_to_json(report: PortReport, strict: bool) -> dict:
    digests = report.digests
    return {
        "id": report.id,
        "declared": report.declared,
        "status": report.status_after_strict(strict),
        "checks": [{"check": row.check, "status": row.status, "detail": row.detail}
                   for row in report.rows],
        "manifest_warnings": list(report.warnings),
        "manifest_errors": list(report.manifest_errors),
        "digests": {
            "before": digests.before.as_dict() if digests.before else None,
            "after": digests.after.as_dict() if digests.after else None,
            "recorded": digests.recorded,
            "error": digests.error,
        },
    }


# ------------------------------------------------------------------ main

def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="端口兼容校验：compat.yaml schema v1 + 契约 §2 六条不变量 + inv7 包身份闸（只读，不跑 gradle）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument("--port", default="", metavar="ID1,ID2",
                        help="只校验这些 port（逗号分隔）")
    parser.add_argument("--all", action="store_true",
                        help="校验 batch/games.tsv 里的全部 port")
    parser.add_argument("--games-file", default="", metavar="PATH",
                        help="游戏清单（缺省 <repo>/batch/games.tsv）")
    parser.add_argument("--game-root-base", default=r"C:\game", metavar="DIR",
                        help="游戏根基址（games.tsv 相对路径按它解析；缺省 C:\\game）")
    parser.add_argument("--repo-root", default="", metavar="DIR",
                        help="仓根覆盖（缺省取本脚本的上级目录）")
    parser.add_argument("--strict", action="store_true",
                        help="严格闸：WARN 升 FAIL（收口最终闸用；默认 WARN 不判红）")
    parser.add_argument("--json-out", default="", metavar="PATH",
                        help="另写机器可读 JSON 结果")
    return parser


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stderr.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    args = build_parser().parse_args(argv)
    repo = Path(args.repo_root).resolve() if args.repo_root else Path(__file__).resolve().parent.parent
    games_file = Path(args.games_file).resolve() if args.games_file else repo / "batch" / "games.tsv"
    base = Path(args.game_root_base)
    rows, error = cm.read_games_rows(games_file)
    if error:
        print("[validate_port] %s" % error, file=sys.stderr)
        return 2
    by_id = {row.id: row for row in rows}
    if args.all and args.port.strip():
        print("[validate_port] --all 与 --port 只能二选一", file=sys.stderr)
        return 2
    if args.all:
        wanted = [row.id for row in rows]
    elif args.port.strip():
        wanted = [item.strip() for item in args.port.split(",") if item.strip()]
        unknown = [item for item in wanted if item not in by_id]
        if unknown:
            print("[validate_port] --port 里有未知 id：%s（清单里有 %s）"
                  % (unknown, sorted(by_id)), file=sys.stderr)
            return 2
    else:
        print("[validate_port] 必须给 --port 或 --all（--help 看用法）", file=sys.stderr)
        return 2
    print("== validate_port：契约 §2 六条不变量 + inv7 包身份闸（compat.yaml schema v1）==")
    print("仓根：%s" % repo)
    print("游戏清单：%s（%d 款；校验 %d 款）" % (games_file, len(rows), len(wanted)))
    print("游戏根基址：%s；严格闸：%s" % (base, "开（WARN=FAIL）" if args.strict else "关（WARN 不判红）"))
    print("")
    reports = []
    for port_id in wanted:
        row = by_id.get(port_id)
        game_root = None
        if row is not None and row.game_root:
            game_root = cm.resolve_game_root(base, row.game_root)
        reports.append(validate_one(repo, row, port_id, game_root))
    for report in reports:
        print_report(report, args.strict)
        print("")
    failed = [report for report in reports if report.status_after_strict(args.strict) == "FAIL"]
    warned = [report for report in reports
              if report.status_after_strict(args.strict) == "WARN"]
    declared = sum(1 for report in reports if report.declared)
    print("== 汇总 ==")
    print("  port %d 款：compat.yaml 已声明 %d / legacy %d；FAIL %d；WARN %d"
          % (len(reports), declared, len(reports) - declared, len(failed), len(warned)))
    if failed:
        print("  红：%s" % "、".join(report.id for report in failed))
    if args.json_out:
        payload = {
            "schema": 1,
            "generated_at": cm.now_stamp_name(),
            "repo": str(repo),
            "games_file": str(games_file),
            "game_root_base": str(base),
            "strict": bool(args.strict),
            "ports": [report_to_json(report, args.strict) for report in reports],
            "summary": {
                "ports": len(reports),
                "declared": declared,
                "legacy": len(reports) - declared,
                "fail": len(failed),
                "warn": len(warned),
            },
        }
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
                            encoding="utf-8", newline="\n")
        print("  JSON：%s" % out_path)
    if failed:
        print("结论：FAIL（%d 款有不变量的红）" % len(failed))
        return 1
    print("结论：PASS（0 款 FAIL；WARN %d）" % len(warned))
    return 0


if __name__ == "__main__":
    sys.exit(main())
