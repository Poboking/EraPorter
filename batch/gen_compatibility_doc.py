#!/usr/bin/env python3
"""从 ports/<id>/compat.yaml、MANIFEST.tsv 与 batch/games.tsv 生成逐游戏兼容矩阵。

用法：
    python batch/gen_compatibility_doc.py          # 写 docs/compatibility.md 并同步 COMPAT-ARCH.md 表 2
    python batch/gen_compatibility_doc.py --check  # 只读校验两份文档是否与数据一致（CI 用）

数据源口径：
  - 端口全集与顺序参考 batch/games.tsv 的 id 列；port 元数据读 ports/<id>/compat.yaml；
  - 降级条数 = allowlist.file 指向 TSV 中非空非注释（不以 # 开头）行数；
  - 补丁数 = compat.patches 列表长度；ERB 补层 = compat.erb 列表；
  - 「已发布清单」指仓根 MANIFEST.tsv 收录记录，未收录但在 games.tsv 里的记 games.tsv 状态。
需要 PyYAML（README「准备」一节已要求 pip install pyyaml）。除此之外只用标准库。
"""
from __future__ import annotations

import argparse
import csv
import sys
from collections import Counter
from pathlib import Path

import yaml

ARCH_BEGIN = "<!-- BEGIN GENERATED TABLE 2 (gen_compatibility_doc.py) -->"
ARCH_END = "<!-- END GENERATED TABLE 2 -->"


def read_tsv(path: Path) -> list[dict[str, str]]:
    if not path.is_file():
        return []
    with path.open("r", encoding="utf-8", newline="") as fh:
        lines = [ln for ln in fh if ln.strip() and not ln.lstrip().startswith("#")]
    if not lines:
        return []
    return list(csv.DictReader(lines, delimiter="\t"))


def count_allowlist(port_dir: Path, manifest: dict) -> int:
    al = manifest.get("allowlist")
    if not al:
        return 0
    rel = al.get("file") if isinstance(al, dict) else str(al)
    if not rel:
        return 0
    target = port_dir / rel
    if not target.is_file():
        raise FileNotFoundError(f"allowlist 文件不存在：{target}")
    n = 0
    for raw in target.read_text(encoding="utf-8").splitlines():
        s = raw.strip()
        if s and not s.startswith("#"):
            n += 1
    return n


def collect_rows(repo: Path) -> tuple[list[dict], dict[str, dict]]:
    manifest_by_id = {r["id"]: r for r in read_tsv(repo / "MANIFEST.tsv") if r.get("id")}
    games_rows = read_tsv(repo / "batch" / "games.tsv")
    ports_dir = repo / "ports"
    port_ids = [r["id"] for r in games_rows if r.get("id")]
    for extra in sorted(p.name for p in ports_dir.iterdir() if p.is_dir() and (p / "compat.yaml").is_file()):
        if extra not in port_ids:
            port_ids.append(extra)

    rows = []
    for pid in port_ids:
        port_dir = ports_dir / pid
        manifest_path = port_dir / "compat.yaml"
        data = yaml.safe_load(manifest_path.read_text(encoding="utf-8")) or {}
        compat = data.get("compat") or {}
        erb_list = list(compat.get("erb") or [])
        patches = list(compat.get("patches") or [])
        allow_n = count_allowlist(port_dir, data)
        engine = (data.get("engine") or {}).get("profile", "?")
        man = manifest_by_id.get(pid)
        if man:
            status = f"MANIFEST {man.get('status', '')}".strip()
            name = man.get("game_name") or pid
            version = man.get("version") or "—"
        else:
            g = next((r for r in games_rows if r.get("id") == pid), None)
            st = (g or {}).get("status", "已声明")
            status = f"games.tsv {st}（未进 MANIFEST）"
            name = (g or {}).get("app_label") or pid
            version = "—"
        rows.append({
            "id": pid,
            "name": name,
            "engine": engine,
            "allow": allow_n,
            "patches": len(patches),
            "erb_list": erb_list,
            "erb_n": len(erb_list),
            "status": status,
            "in_manifest": man is not None,
            "version": version,
            "zero_aux": allow_n == 0 and len(patches) == 0 and len(erb_list) == 0,
        })
    profile_order = {"v24_1824": 0, "em_ee_1824_v22": 1, "snake_4981": 2}
    rows.sort(key=lambda r: (profile_order.get(r["engine"], 9), r["id"]))
    return rows, manifest_by_id


def profile_dist(rows: list[dict]) -> str:
    c = Counter(r["engine"] for r in rows)
    return " / ".join(f"`{k}` {c[k]} 款" for k in ("v24_1824", "em_ee_1824_v22", "snake_4981") if c[k])


def render_doc(repo: Path, rows: list[dict]) -> str:
    rel_rows = [r for r in rows if r["in_manifest"]]
    zero_all = [r for r in rows if r["zero_aux"]]
    zero_rel = [r for r in rel_rows if r["zero_aux"]]
    allow_rows = [r for r in rows if r["allow"] > 0]
    patch_rows = [r for r in rows if r["patches"] > 0]
    erb_rows = [r for r in rows if r["erb_n"] > 0]
    total_allow = sum(r["allow"] for r in rows)
    total_patch = sum(r["patches"] for r in rows)
    total_erb = sum(r["erb_n"] for r in rows)

    lines = [
        "# 逐游戏实测兼容矩阵",
        "",
        "> **本文档由脚本生成，请勿手工改数字。**",
        "> 生成：`python batch/gen_compatibility_doc.py`；一致性检查：`python batch/gen_compatibility_doc.py --check`。",
        "> 数据源：`ports/<id>/compat.yaml`、各端口 `parse-allowlist.tsv`、`MANIFEST.tsv`（已发布 APK 清单）与 `batch/games.tsv`（在册端口清单）。",
        "",
        "## 汇总",
        "",
        f"- **端口总数**：`ports/` 与 `batch/games.tsv` 共登记 **{len(rows)}** 个端口；其中 **{len(rel_rows)}** 款收录于根目录 `MANIFEST.tsv`（对应已发布批次产物），其余端口已在仓内声明并记录状态但未进该批 `MANIFEST.tsv`。",
        f"- **引擎档分布**：全部 {len(rows)} 端口为 {profile_dist(rows)}；已发布 {len(rel_rows)} 款为 {profile_dist(rel_rows)}。",
        f"- **零补层直接运行**：{len(rows)} 个端口中 **{len(zero_all)}** 款零降级切片、零补丁、零 ERB 补层（已发布 {len(rel_rows)} 款中占 **{len(zero_rel)}** 款），只靠选对引擎档与运行时编过并跑通。",
        f"- **降级清单**：共 **{total_allow}** 条，分布在 {len(allow_rows)} 款（" + "、".join(f"`{r['id']}` {r['allow']}" for r in allow_rows) + "）。这些函数被替换为调用时抛出对应原版错误的桩，不会静默返回虚假结果。",
        f"- **语料补丁**：共 **{total_patch}** 份，分布在 {len(patch_rows)} 款（" + "、".join(f"`{r['id']}` {r['patches']}" for r in patch_rows) + "），用于修语料自带笔误或原版词法差异（逐份原因见各 `compat.yaml` 的 `reason` 与 `anchor`）。",
        f"- **ERB 补层**：共 **{total_erb}** 份文件，分布在 {len(erb_rows)} 款（" + "、".join(f"`{r['id']}` {', '.join('`' + e + '`' for e in r['erb_list'])}" for r in erb_rows) + "）。",
        "",
        "## 端口明细",
        "",
        "| Port（id） | 游戏 / 显示名 | 引擎档 | 降级条数 | 补丁数 | ERB 补层 | 发布清单状态 | 版本 | 零补层 |",
        "|---|---|---|---:|---:|---|---|---|",
    ]
    for r in rows:
        erb_cell = "<br>".join(f"`{e}`" for e in r["erb_list"]) if r["erb_list"] else "—"
        name_esc = r["name"].replace("|", "\\|")
        lines.append(
            f"| [`{r['id']}`](../ports/{r['id']}/) | {name_esc} | `{r['engine']}` | {r['allow']} | "
            f"{r['patches']} | {erb_cell} | {r['status']} | {r['version']} | {'✅' if r['zero_aux'] else '—'} |"
        )

    lines += [
        "",
        "## 口径与验证边界",
        "",
        "1. **`MANIFEST.tsv` 与 `ports/` 数量不同的原因**：根目录 `MANIFEST.tsv` 是某次打包机 `out/` 归档产物清单快照（含对应 APK 的 sha256、体积、包名与版本），只收录当批已发布包；`ports/<id>/` 与 `batch/games.tsv` 记录所有在册兼容声明，二者差 1 款时以本表「发布清单状态」列区分。本地重新出包后最新的产物清单在 `out/MANIFEST.tsv`（不入库），可用 `python batch/manifest.py --check` 校验实物一致性。",
        "2. **降级清单的含义**：列入 allowlist 的切片会被替换成「调用即抛出对应原版错误」的桩，不参与正常游戏路径；只有确认原版 Emuera 同样拒绝（附 C# 锚）的代码才允许入清单，严禁用降级清单掩盖引擎缺陷。",
        "3. **验证范围与快照边界**：已发布包的实测基线为 Android 模拟器（AVD `eratw_api34`，x86_64 + `libndk_translation`）首事件冒烟（装得上、冷启动、进正片、能推进、无脚本红字、被测进程无 FATAL）与桌面 `vmdbg` 检查；**真机机型差异尚未覆盖**，也不代表全流程零缺陷。这里是「已验证过的基线」，不是对任意第三方游戏或后续版本的无条件承诺。",
        "4. **引擎档 × 方言分歧表**：三档在字符串比较、`GETNUM` 昵称键、`RELATION` 逆引上的行为差异见 [README 引擎档一节](../README.md) 或 [COMPAT-ARCH.md](COMPAT-ARCH.md) 的表 1。",
        "",
    ]
    return "\n".join(lines)


def render_arch_table2(rows: list[dict]) -> str:
    block = [
        ARCH_BEGIN,
        "### 表 2：档位 → 在用游戏 → 适配手段",
        "",
        "> 本小节由 `python batch/gen_compatibility_doc.py` 自动生成；更多口径与发布清单状态见 [compatibility.md](compatibility.md)。",
        "",
        "| id | 游戏 | 引擎档 | 降级切片 | 补丁 | erb 补层 | allowlist |",
        "|---|---|---|---:|---:|---:|---|",
    ]
    for r in rows:
        name_esc = r["name"].replace("|", "\\|")
        block.append(
            f"| {r['id']} | {name_esc} | {r['engine']} | {r['allow']} | {r['patches']} | "
            f"{r['erb_n'] if r['erb_n'] else '—'} | {'Y' if r['allow'] else '—'} |"
        )
    allow_rows = [r for r in rows if r["allow"] > 0]
    patch_rows = [r for r in rows if r["patches"] > 0]
    erb_rows = [r for r in rows if r["erb_n"] > 0]
    total_allow = sum(r["allow"] for r in rows)
    total_patch = sum(r["patches"] for r in rows)
    total_erb = sum(r["erb_n"] for r in rows)
    block += [
        "",
        f"**汇总**：{len(rows)} 个在册端口（其中 {sum(1 for r in rows if r['in_manifest'])} 款进根目录 `MANIFEST.tsv`）；"
        f"{len(allow_rows)} 款有降级切片共 {total_allow} 个（" + "、".join(f"{r['id']} {r['allow']}" for r in allow_rows) + "）；"
        f"{len(patch_rows)} 款带语料补丁共 {total_patch} 份（" + "、".join(f"{r['id']} {r['patches']}" for r in patch_rows) + "）；"
        f"{len(erb_rows)} 款有 erb 补层共 {total_erb} 份文件（" + "；".join(f"{r['id']}：" + "、".join(r['erb_list']) for r in erb_rows) + "）。",
        ARCH_END,
    ]
    return "\n".join(block)


def update_arch(text: str, rows: list[dict]) -> str:
    block = render_arch_table2(rows)
    if ARCH_BEGIN in text and ARCH_END in text:
        s = text.index(ARCH_BEGIN)
        e = text.index(ARCH_END) + len(ARCH_END)
        return text[:s] + block + text[e:]
    start_heading = "### 表 2：档位 → 在用游戏 → 适配手段"
    s = text.index(start_heading)
    e = text.index("\n---\n\n## 2.", s)
    return text[:s] + block + text[e:]


def main() -> int:
    parser = argparse.ArgumentParser(description="生成逐游戏兼容矩阵并同步 COMPAT-ARCH.md 表 2")
    parser.add_argument("--check", action="store_true", help="只校验不写入；不一致退出 1")
    args = parser.parse_args()
    repo = Path(__file__).resolve().parent.parent
    rows, _ = collect_rows(repo)
    doc = render_doc(repo, rows)
    doc_path = repo / "docs" / "compatibility.md"
    arch_path = repo / "docs" / "COMPAT-ARCH.md"
    arch_text = arch_path.read_text(encoding="utf-8").replace("\r\n", "\n")
    new_arch = update_arch(arch_text, rows)
    old_doc = doc_path.read_text(encoding="utf-8").replace("\r\n", "\n") if doc_path.is_file() else ""

    if args.check:
        bad = []
        if old_doc != doc:
            bad.append(str(doc_path.relative_to(repo)))
        if arch_text != new_arch:
            bad.append(str(arch_path.relative_to(repo)) + "（表 2）")
        if bad:
            print("[gen_compatibility_doc] 文档与 compat.yaml/TSV 数据不一致，请运行 python batch/gen_compatibility_doc.py 更新：" + "、".join(bad))
            return 1
        print(f"[gen_compatibility_doc] OK：{len(rows)} 个端口，docs/compatibility.md 与 COMPAT-ARCH.md 表 2 均为最新。")
        return 0

    doc_path.write_text(doc, encoding="utf-8", newline="\n")
    arch_path.write_text(new_arch, encoding="utf-8", newline="\n")
    print(f"[gen_compatibility_doc] 已写入 {doc_path.name}（{len(rows)} 端口）并同步 {arch_path.name} 表 2。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
