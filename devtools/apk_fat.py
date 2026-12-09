#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""apk_fat.py —— 把「大块只读资产」直接写进 APK，绕过 AGP 的三次全树复制。

## 为什么要这一支

本机文件系统**单文件创建固定 ~4-5 ms，与文件体积无关**（4 KiB 与 1 MiB 同价，实测见
`pack_bench.py` 头注）。随包资产 11,477 件里有 11,220 件是只读的大块素材
（`resources/` 4,482 / `bad/` 6,572 / `sound/` 166），AGP 的资产链要把它们各复制一遍：

| 阶段 | 干什么 | 本机耗时 |
|---|---|---|
| `stageGameAssets` | 语料 → staging | 225.7 s → **10.9 s**（改目录 junction 后） |
| `mergeReleaseAssets` | staging → intermediates | 118.9 s |
| `compressReleaseAssets` | 再复制一遍 + 压 55 MiB | 209.9 s |
| `packageRelease` | aapt2 link + zip + 签名 | 79.7 s |

后三段合计 408 s，其中 95% 是「把 833 MiB 拆成 11k 个文件再写一遍」。这一支的做法是：
让 AGP 只打包小件（CSV/plugins/erbc.v1/配置，约 257 件），大块素材由本工具**一次流式
追加**进 zip，再交给 build-tools 的 `zipalign` + `apksigner`。

## 关键约束（为什么不是「重打一个 zip」）

1. **薄 APK 的条目一律原样搬运**：只搬本地头 + 已压缩字节，不解压不重压 ⇒ 已有的
   `resources.arsc`（必须 STORED + 4 字节对齐）、dex、`.so` 一个字节都不变。
2. **v1 签名的三个文件（`META-INF/*.SF` / `*.RSA` / `MANIFEST.MF`）必须丢掉**：追加条目
   会让旧签名失效，留着会与新签名重复（zip 里同名条目 = 解析失败）。丢掉是安全的——
   v2/v3 签名块本来就在 CD 之前，本工具按 CD 重建 zip 时自然不带它。
3. **压缩口径必须与 AGP 一致**：后缀表从薄 APK 里的 `assets/erbc.v1/package.report` 的
   `no-compress-suffixes` 读（出包期自述面的唯一单源），不在这里另抄一份。
4. **对齐在写入时自对齐（PERF-FAT-ALIGN）**：STORED 条目的数据起点垫 extra field 到
   4 字节对齐（与 zipalign 同款做法），写完只跑 `zipalign -c` 做 fail-closed 校验，
   不再重写 900 MiB 的成品（旧的重写步实测 3.5s，纯浪费）。

## 用法

    python devtools/apk_fat.py --thin <薄APK> --assets <staging根> \\
        --dirs resources,sound,bad --out <成品APK> \\
        --zipalign <path> --apksigner-jar <path> --keystore ... [--unsigned-only]

`--unsigned-only` 只做追加 + 对齐，不签名（自测用）。
"""

from __future__ import annotations

import argparse
import concurrent.futures
import os
import struct
import subprocess
import sys
import time
import zipfile
import zlib
from pathlib import Path

# 与 AGP 同口径：这些后缀在 aapt2 的 noCompress 表里，落 STORED。
# 真正的表从 package.report 读；这里是读不到时的兜底（与 buildSrc bundledSuffixes 同值域）。
FALLBACK_NOCOMPRESS = {
    "webp", "ogg", "erbc", "meta", "parts", "report", "db", "als", "csv", "xml",
    "xlsx", "png", "jpg", "jpeg", "gif", "config", "bat", "disabled", "erb", "html",
    "json", "ttf", "otf", "ttc", "woff", "woff2",
}

# v1 签名三件套：追加条目后必须丢弃（见文件头第 2 条）。
V1_SIG_PREFIXES = ("META-INF/MANIFEST.MF", "META-INF/")
V1_SIG_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC")

LOCAL_SIG = b"PK\x03\x04"
CENTRAL_SIG = b"PK\x01\x02"
EOCD_SIG = b"PK\x05\x06"


def log(msg: str) -> None:
    print(f"[apk_fat] {msg}", flush=True)


def read_package_report(thin: Path) -> dict:
    """从薄 APK 里读出包期自述面（`no-compress-suffixes` 等）。"""
    try:
        with zipfile.ZipFile(thin) as zf:
            raw = zf.read("assets/erbc.v1/package.report")
    except (KeyError, zipfile.BadZipFile, OSError):
        return {}
    out = {}
    for line in raw.decode("utf-8", "replace").splitlines():
        key, _, value = line.partition(" ")
        out[key.strip()] = value.strip()
    return out


def parse_central_directory(path: Path) -> tuple[list[dict], int, bytes]:
    """读 EOCD + 中央目录，返回 (条目表, CD 起始偏移, EOCD 原始 22 字节)。"""
    size = path.stat().st_size
    with open(path, "rb") as fh:
        tail_len = min(size, 66_000)
        fh.seek(size - tail_len)
        tail = fh.read()
        idx = tail.rfind(EOCD_SIG)
        if idx < 0:
            raise SystemExit(f"薄 APK 找不到 EOCD：{path}")
        eocd = tail[idx:idx + 22]
        if len(eocd) < 22:
            raise SystemExit(f"EOCD 被截断：{path}")
        (_, disk, cd_disk, n_disk, n_total, cd_size, cd_off, comment_len) = struct.unpack(
            "<4sHHHHIIH", eocd
        )
        if n_total == 0xFFFF or cd_off == 0xFFFFFFFF or cd_size == 0xFFFFFFFF:
            raise SystemExit("薄 APK 是 ZIP64 形态（本工具不支持；出包侧不该出现）")
        if disk != 0 or cd_disk != 0:
            raise SystemExit("薄 APK 是多卷形态（不支持）")
        fh.seek(cd_off)
        cd = fh.read(cd_size)
    entries = []
    pos = 0
    while pos + 46 <= len(cd):
        if cd[pos:pos + 4] != CENTRAL_SIG:
            raise SystemExit(f"中央目录签名不符（偏移 {pos}）")
        (_, made_by, need, flags, method, mtime, mdate, crc, csize, usize,
         name_len, extra_len, comment_len, disk_start, iattr, eattr, lho) = struct.unpack(
            "<4sHHHHHHIIIHHHHHII", cd[pos:pos + 46]
        )
        name = cd[pos + 46:pos + 46 + name_len].decode("utf-8", "replace")
        entries.append({
            "name": name,
            "made_by": made_by,
            "need": need,
            "flags": flags,
            "method": method,
            "mtime": mtime,
            "mdate": mdate,
            "crc": crc,
            "csize": csize,
            "usize": usize,
            "iattr": iattr,
            "eattr": eattr,
            "lho": lho,
        })
        pos += 46 + name_len + extra_len + comment_len
    return entries, cd_off, eocd


def is_v1_signature(name: str) -> bool:
    if not name.startswith("META-INF/"):
        return False
    if "/" in name[len("META-INF/"):]:
        return False
    return name == "META-INF/MANIFEST.MF" or name.upper().endswith(V1_SIG_SUFFIXES)


def local_payload(path: Path, entry: dict) -> tuple[bytes, bytes]:
    """返回 (本地头原文, 已压缩字节)：原样搬运，不解压不重压。

    fail-closed：本地头与中央目录必须自洽（csize/crc 一致、无 data descriptor）。
    带 data descriptor（flags bit3）的条目本地头里 csize=0、真值在数据尾 —— 原样搬运会
    产出「本地说 0、中央说 N」的自相矛盾条目，libziparchive 装机时直接拒包；不支持就
    当场拒绝，绝不静默产出坏包。
    """
    with open(path, "rb") as fh:
        fh.seek(entry["lho"])
        head = fh.read(30)
        if head[:4] != LOCAL_SIG:
            raise SystemExit(f"本地头签名不符：{entry['name']}")
        (_need, flags, _method, _mt, _md, crc, csize, usize,
         name_len, extra_len) = struct.unpack("<HHHHHIIIHH", head[4:30])
        if flags & 0x0008:
            raise SystemExit(
                f"条目带 data descriptor（flags=0x{flags:04x}，不支持）：{entry['name']}"
            )
        # 本地头与中央目录自洽（bit3 未置位 ⇒ 两处必须同值）：
        if (csize, crc) != (entry["csize"], entry["crc"]):
            raise SystemExit(
                f"本地头与中央目录不一致（local csize={csize} crc={crc:#x} vs "
                f"cd csize={entry['csize']} crc={entry['crc']:#x}）：{entry['name']}"
            )
        del usize
        head_full = head + fh.read(name_len + extra_len)
        data = fh.read(entry["csize"])
    if len(data) != entry["csize"]:
        raise SystemExit(f"条目数据被截断：{entry['name']}")
    return head_full, data


def dos_datetime(src: Path) -> tuple[int, int]:
    st = src.stat()
    t = time.localtime(st.st_mtime)
    # DOS 时间域下限 1980：mtime 早于它（时钟漂移/异常源）会让 struct.pack("<H") 抛
    # OverflowError，整个出包中断 —— 钳到 1980-01-01，比中断好（读数只影响 zip 时间戳）。
    if t.tm_year < 1980:
        return 0, (1 << 5) | 1
    ddate = ((t.tm_year - 1980) << 9) | (t.tm_mon << 5) | t.tm_mday
    dtime = (t.tm_hour << 11) | (t.tm_min << 5) | (t.tm_sec // 2)
    return dtime, ddate


def compress_one(path: Path, store: bool, level: int) -> dict:
    """读一个源文件并压成 zip 条目载荷（zlib 在 C 里跑，线程间释放 GIL ⇒ 真并行）。"""
    raw = path.read_bytes()
    crc = zlib.crc32(raw) & 0xFFFFFFFF
    if store:
        payload = raw
        method = 0
    else:
        # 必须是**裸 deflate**（wbits=-15）：zip 条目不接受 zlib 头/尾（adler32），
        # 用 zlib.compress 会写出「解压时 invalid stored block lengths」的坏包。
        comp = zlib.compressobj(level, zlib.DEFLATED, -15)
        payload = comp.compress(raw) + comp.flush()
        method = 8
    return {"raw_size": len(raw), "payload": payload, "method": method, "crc": crc}


class ZipWriter:
    """顺序写 zip：先写本地条目，最后回填中央目录。"""

    def __init__(self, out: Path):
        self.fh = open(out, "wb")
        self.entries: list[dict] = []
        self.offset = 0

    def add_raw(self, name: str, head: bytes, data: bytes, entry: dict) -> None:
        """原样搬一个已有条目（head 里已含名字与 extra）。"""
        self.fh.write(head)
        self.fh.write(data)
        rec = dict(entry)
        rec["lho"] = self.offset
        self.entries.append(rec)
        self.offset += len(head) + len(data)

    def add_new(self, name: str, packed: dict, mtime: int, mdate: int) -> None:
        name_b = name.encode("utf-8")
        csize = len(packed["payload"])
        usize = packed["raw_size"]
        # zipalign 自对齐（PERF-FAT-ALIGN）：STORED 条目的数据起点必须 4 字节对齐，
        # 余量垫在 local extra field（0x0000 填充，zipalign 的同款做法）。
        # 注意：r 为奇数时不存在「既 4 对齐又偶数长」的垫量（pad ≡ -r mod 4 且偶数无解），
        # 此时 extra 总长必然是奇数 —— zipalign 自己也这么干；libziparchive 按长度跳过
        # extra 不解析内容，apksigner verify 实测放行（2026-12-08 审计确认）。
        extra = b""
        if packed["method"] == 0:
            r = (self.offset + 30 + len(name_b)) % 4
            extra = b"\x00" * ((4 - r) % 4)
        # 版本需求 20 = 2.0；flags 0 = 无数据描述符、文件名 ASCII（资产名全是 ASCII）。
        head = struct.pack(
            "<4sHHHHHIIIHH",
            LOCAL_SIG, 20, 0, packed["method"], mtime, mdate,
            packed["crc"], csize, usize, len(name_b), len(extra),
        ) + name_b + extra
        self.fh.write(head)
        self.fh.write(packed["payload"])
        self.entries.append({
            "name": name,
            "made_by": 20,
            "need": 20,
            "flags": 0,
            "method": packed["method"],
            "mtime": mtime,
            "mdate": mdate,
            "crc": packed["crc"],
            "csize": csize,
            "usize": usize,
            "iattr": 0,
            "eattr": 0,
            "lho": self.offset,
        })
        self.offset += len(head) + csize

    def close(self) -> None:
        # ZIP32 硬上限：中央目录起点与条目总数一旦越过 32 位域（4 GiB / 65535 条），
        # EOCD 回填会静默截断成坏包 —— 当场拒绝，比产出装机即坏的文件好。
        if self.offset > 0xFFFFFFFF or len(self.entries) > 0xFFFE:
            raise SystemExit(
                f"产物越 ZIP32 上限（偏移 {self.offset} / 条目 {len(self.entries)}）："
                "本工具不支持 ZIP64，资产面已膨胀到必须换链路的程度",
            )
        cd_start = self.offset
        for e in self.entries:
            name_b = e["name"].encode("utf-8")
            rec = struct.pack(
                "<4sHHHHHHIIIHHHHHII",
                CENTRAL_SIG, e["made_by"], e["need"], e["flags"], e["method"],
                e["mtime"], e["mdate"], e["crc"], e["csize"], e["usize"],
                len(name_b), 0, 0, 0, e["iattr"], e["eattr"], e["lho"],
            ) + name_b
            self.fh.write(rec)
            self.offset += len(rec)
        cd_size = self.offset - cd_start
        self.fh.write(struct.pack(
            "<4sHHHHIIH", EOCD_SIG, 0, 0, len(self.entries), len(self.entries),
            cd_size, cd_start, 0,
        ))
        self.fh.close()


def run(cmd: list[str]) -> None:
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise SystemExit(
            f"命令失败（exit={proc.returncode}）：{' '.join(cmd)}\n"
            f"--- stdout ---\n{proc.stdout}\n--- stderr ---\n{proc.stderr}"
        )


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--thin", required=True, help="AGP 产出的薄 APK（只含小件资产）")
    ap.add_argument("--assets", required=True, help="大块资产的 staging 根")
    ap.add_argument("--dirs", default="resources,sound,bad", help="要追加的顶层目录（逗号分隔）")
    ap.add_argument("--entry-prefix", default="assets/",
                    help="APK 内条目前缀（AGP 的 assets.srcDir 映射到 `assets/`；改了要同步 GameAssetInstaller）")
    ap.add_argument("--out", required=True, help="成品 APK 路径")
    ap.add_argument("--level", type=int, default=6,
                    help="DEFLATE 级别（缺省 6 = Java Deflater.DEFAULT_COMPRESSION，与 AGP/zipflinger 同档；"
                         "PERF-FAT-LEVEL 实测 9→6 压缩段 8.8s→约 4s，43 MiB 资产体积仅 +~1 MiB）")
    ap.add_argument("--workers", type=int, default=0, help="并行压缩线程（缺省 = CPU 数）")
    ap.add_argument("--zipalign", default="", help="build-tools 的 zipalign 路径")
    ap.add_argument("--apksigner-jar", default="", help="build-tools 的 apksigner.jar 路径")
    ap.add_argument("--java", default="", help="java 可执行文件（跑 apksigner.jar 用）")
    ap.add_argument("--keystore", default="", help="签名 keystore")
    ap.add_argument("--ks-pass", default="", help="keystore 口令（pass:xxx 形式）")
    ap.add_argument("--key-alias", default="", help="key alias")
    ap.add_argument("--key-pass", default="", help="key 口令")
    ap.add_argument("--unsigned-only", action="store_true", help="只追加 + 对齐，不签名")
    ap.add_argument("--report", default="", help="把读数写成 JSON")
    args = ap.parse_args()
    # 口令优先取环境变量：Gradle 的 --info 会打印命令行，口令不该落在构建日志里。
    if not args.ks_pass:
        args.ks_pass = os.environ.get("ERATW_KS_PASS", "")
    if not args.key_pass:
        args.key_pass = os.environ.get("ERATW_KEY_PASS", "") or args.ks_pass

    thin = Path(args.thin)
    root = Path(args.assets)
    out = Path(args.out)
    if not thin.is_file():
        raise SystemExit(f"薄 APK 不存在：{thin}")
    if not root.is_dir():
        raise SystemExit(f"资产 staging 根不存在：{root}")
    out.parent.mkdir(parents=True, exist_ok=True)

    t_all = time.time()
    report = read_package_report(thin)
    nocompress = set(
        s.strip().lower() for s in report.get("no-compress-suffixes", "").split(",") if s.strip()
    ) or FALLBACK_NOCOMPRESS
    log(f"压缩口径：noCompress {len(nocompress)} 条（来自 {report.get('schema', '兜底表')}）")

    # ---- 1. 收集大块资产 ----
    t0 = time.time()
    big: list[tuple[str, Path]] = []
    for name in [d.strip() for d in args.dirs.split(",") if d.strip()]:
        base = root / name
        if not base.is_dir():
            log(f"跳过不存在的目录：{base}")
            continue
        for dirpath, _dirnames, filenames in os.walk(base):
            for fn in filenames:
                src = Path(dirpath) / fn
                rel = src.relative_to(root).as_posix()
                big.append((args.entry_prefix + rel, src))
    big.sort()
    log(f"待追加 {len(big)} 件（{sum(p.stat().st_size for _, p in big) / 1048576:.1f} MiB），"
        f"扫描 {time.time() - t0:.2f}s")

    # ---- 2. 搬薄 APK 的条目（丢 v1 签名三件套）----
    entries, _cd_off, _eocd = parse_central_directory(thin)
    writer = ZipWriter(out)
    kept = dropped = 0
    for e in entries:
        if is_v1_signature(e["name"]):
            dropped += 1
            continue
        head, data = local_payload(thin, e)
        writer.add_raw(e["name"], head, data, e)
        kept += 1
    log(f"搬运薄 APK 条目 {kept} 条（丢 v1 签名 {dropped} 条），偏移 {writer.offset / 1048576:.1f} MiB")

    # ---- 3. 并行压缩 + 顺序追加 ----
    t1 = time.time()
    workers = args.workers or (os.cpu_count() or 4)
    stored = deflated = 0
    stored_bytes = deflated_bytes = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        # 分批提交：批内已完成 future 的载荷都攥在内存里，按件数分批遇上大文件会爆
        # （512 × 50 MiB = 25 GiB）。件数与累计字节双上限，把峰值钉在 ~384 MiB。
        batch_files = 512
        batch_bytes = 256 * 1024 * 1024
        start = 0
        while start < len(big):
            chunk: list[tuple[str, Path]] = []
            acc = 0
            for rel, src in big[start:]:
                if chunk and (len(chunk) >= batch_files or acc >= batch_bytes):
                    break
                chunk.append((rel, src))
                acc += src.stat().st_size
            start += len(chunk)
            jobs = []
            for rel, src in chunk:
                suffix = rel.rsplit(".", 1)[-1].lower() if "." in rel else rel.rsplit("/", 1)[-1].lower()
                store = suffix in nocompress
                jobs.append((rel, src, store))
            futures = [pool.submit(compress_one, src, store, args.level) for rel, src, store in jobs]
            for (rel, src, store), fut in zip(jobs, futures):
                packed = fut.result()
                mtime, mdate = dos_datetime(src)
                writer.add_new(rel, packed, mtime, mdate)
                if packed["method"] == 0:
                    stored += 1
                    stored_bytes += packed["raw_size"]
                else:
                    deflated += 1
                    deflated_bytes += packed["raw_size"]
    log(f"追加完成：STORED {stored} 件 {stored_bytes / 1048576:.1f} MiB · "
        f"DEFLATE {deflated} 件 {deflated_bytes / 1048576:.1f} MiB · "
        f"压缩段 {time.time() - t1:.1f}s")

    # ---- 4. 中央目录 ----
    writer.close()
    log(f"写出 {out}（{out.stat().st_size / 1048576:.1f} MiB，条目 {len(writer.entries)}）")

    # ---- 5. 对齐校验 + 签名 ----
    # PERF-FAT-ALIGN：对齐已在写入时自对齐（STORED 垫 extra field），这里只跑 zipalign -c
    # 做 fail-closed 校验，不再重写 900 MiB 的文件（旧的重写步实测 3.5s，纯浪费）。
    # 正式包（要签名）必须过这道校验：对齐是 AssetManager 直读 STORED 资产的前提，
    # 缺 zipalign 就静默放行等于 fail-open —— 拒绝执行，逼调用方给 build-tools 路径。
    if args.zipalign:
        t2 = time.time()
        run([args.zipalign, "-c", "-p", "4", str(out)])
        log(f"zipalign -c 校验通过 {time.time() - t2:.1f}s")
    elif not args.unsigned_only:
        raise SystemExit("正式包必须过 zipalign -c 对齐校验：--zipalign 未给（build-tools 未定位？）")
    else:
        log("未给 --zipalign：跳过对齐校验（--unsigned-only 自测路径）")

    if not args.unsigned_only:
        if not (args.apksigner_jar and args.java and args.keystore):
            raise SystemExit("签名参数不全（需要 --apksigner-jar / --java / --keystore）")
        t3 = time.time()
        signed = out.with_suffix(".signed.apk")
        # 口令**绝不进 argv**：apksigner 支持 `env:NAME` 取值，Gradle 打印命令行时只会看到变量名。
        # （2026-12-08 实踩：直接把口令当参数传，构建失败时 Gradle 会把整条命令行连同口令写进日志。）
        ks_pass = args.ks_pass if args.ks_pass.startswith(("pass:", "env:", "file:")) else f"pass:{args.ks_pass}"
        key_pass = args.key_pass if args.key_pass.startswith(("pass:", "env:", "file:")) else f"pass:{args.key_pass}"
        if os.environ.get("ERATW_KS_PASS") and args.ks_pass == os.environ.get("ERATW_KS_PASS"):
            ks_pass = "env:ERATW_KS_PASS"
        if os.environ.get("ERATW_KEY_PASS") and args.key_pass == os.environ.get("ERATW_KEY_PASS"):
            key_pass = "env:ERATW_KEY_PASS"
        run([
            # 内存护栏：apksigner 走 FileChannelDataSource 的 direct buffer，缺省随 JVM
            # 自适应；并行构建把物理内存吃紧时会 OOM（2026-12-08 实测 direct 182KB 分配
            # 失败整包报废）。显式小堆 + 显式 direct 上限，既够用又不跟 daemons 抢内存。
            args.java, "-Xmx1g", "-XX:MaxDirectMemorySize=512m", "-XX:+UseSerialGC",
            "-jar", args.apksigner_jar, "sign",
            "--ks", args.keystore,
            "--ks-pass", ks_pass,
            "--ks-key-alias", args.key_alias,
            "--key-pass", key_pass,
            "--out", str(signed), str(out),
        ])
        os.replace(signed, out)
        log(f"apksigner {time.time() - t3:.1f}s")
        run([args.java, "-Xmx1g", "-XX:MaxDirectMemorySize=512m",
             "-jar", args.apksigner_jar, "verify", "--verbose", str(out)])
        log("apksigner verify 通过")

    total = time.time() - t_all
    log(f"总耗时 {total:.1f}s")
    if args.report:
        import json
        Path(args.report).write_text(json.dumps({
            "entries_total": len(writer.entries),
            "thin_entries": kept,
            "big_entries": len(big),
            "stored": stored,
            "deflated": deflated,
            "bytes_stored": stored_bytes,
            "bytes_deflated": deflated_bytes,
            "apk_bytes": out.stat().st_size,
            "seconds": round(total, 2),
        }, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
