#!/usr/bin/env python3
"""eraTW 红线闸：把「Rust 腿在主语料上必须逐字节等于基线」做成一条可执行命令。

为什么要有它：红线 `b4fc959b / 37865257 / 10889c63` 是本项目判断「Rust 编译器可信」的唯一
硬约束，过去两轮都是靠人肉跑一遍才发现被改坏（其中一次 lane 还自报「不可复现」）。
这条闸把判据固化成数据 + 命令：基线写 `batch/redline-expected.json`，跑完逐件比 sha256。

用法（必须从 Kotera 仓根跑：清单的 compiler-digest 需要仓内源码标记）：

    python batch/redline_check.py            # 默认 exe = Kotera/tools/erbcc-rs/target/release/erbcc.exe
    python batch/redline_check.py --exe <path> --keep

注意：
- eraTW 全量峰值约 9 GB 内存，先关掉其它 JVM（`Get-Process java | Stop-Process`）；
- 必须带 `--engine-profile snake_4981`（红线档，不是 v24）；
- 三个缓存一律关（`ERBCC_META_SCAN_CACHE` / `ERBCC_PARSE_CACHE` / `ERBCC_DIM_CTX_CACHE`），
  否则会读到陈旧 meta 而给出假绿/假红。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
EXPECTED_REL = Path('batch') / 'redline-expected.json'
DEFAULT_EXE_REL = Path('Kotera') / 'tools' / 'erbcc-rs' / 'target' / 'release' / 'erbcc.exe'
ARTIFACTS = ('program.erbc', 'program.meta', 'program.stmt.idx')


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description='eraTW 红线闸（Rust 腿逐字节等于基线）')
    ap.add_argument('--exe', default=str(REPO / DEFAULT_EXE_REL))
    ap.add_argument('--expected', default=str(REPO / EXPECTED_REL))
    ap.add_argument('--profile', default=None, help='缺省取基线文件里的 profile')
    ap.add_argument('--keep', action='store_true', help='保留本次产物目录（排障用）')
    args = ap.parse_args(argv)

    expected = json.loads(Path(args.expected).read_text(encoding='utf-8'))
    profile = args.profile or expected['profile']
    corpus = Path(expected['corpus'])
    exe = Path(args.exe)
    if not exe.is_file():
        print('[redline] 找不到 erbcc.exe：%s' % exe, file=sys.stderr)
        return 2
    if not corpus.is_dir():
        print('[redline] 找不到语料根：%s' % corpus, file=sys.stderr)
        return 2

    env = dict(os.environ)
    for k in ('ERBCC_META_SCAN_CACHE', 'ERBCC_PARSE_CACHE', 'ERBCC_DIM_CTX_CACHE'):
        env[k] = '0'

    out_dir = Path(tempfile.mkdtemp(prefix='eratw-redline-'))
    report = out_dir / 'engine-report.json'
    cmd = [str(exe), 'compile', '--corpus', str(corpus), '--out', str(out_dir),
           '--engine-profile', profile, '--engine-report', str(report)]
    print('[redline] %s' % ' '.join(cmd))
    proc = subprocess.run(cmd, cwd=str(REPO / 'Kotera'), env=env)
    if proc.returncode != 0:
        print('[redline] FAIL：编译退出码 %d（产物不可比）' % proc.returncode, file=sys.stderr)
        return 1

    v1 = out_dir / 'erbc.v1'
    bad = 0
    for name in ARTIFACTS:
        path = v1 / name
        if not path.is_file():
            print('[redline] FAIL：产物缺席 %s' % path, file=sys.stderr)
            bad += 1
            continue
        got = sha256_of(path)
        want = expected['artifacts'][name]
        size = path.stat().st_size
        mark = 'OK  ' if got == want else 'DIFF'
        print('[redline] %s %-18s %12d  %s' % (mark, name, size, got))
        if got != want:
            print('           期望 %s' % want, file=sys.stderr)
            bad += 1

    if not args.keep:
        shutil.rmtree(out_dir, ignore_errors=True)
    else:
        print('[redline] 产物保留在 %s' % out_dir)

    if bad:
        print('[redline] 结论：FAIL（%d 件与基线不符）—— 红线档 %s 上 Rust 腿已偏离基线'
              % (bad, profile), file=sys.stderr)
        return 1
    print('[redline] 结论：PASS（三件与基线逐字节相等，档位 %s）' % profile)
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
