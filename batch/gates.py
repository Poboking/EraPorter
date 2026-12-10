#!/usr/bin/env python3
"""改动后必跑的组合闸：把散着的四条自检串成一条命令。

背景：过去几轮反复出现「改完只跑了单测 / 只跑了一部分闸」而漏掉红线或登记表的情况（红线被改坏过两次，
其中一次 lane 自报「不可复现」）。这里把判据排序固定下来，减少对人肉记忆的依赖。

顺序（便宜的先跑，贵的后跑；任一步红就立刻停）：

    1. manifest --check      清单自洽（sha/字节/行数），秒级
    2. parity_audit          8 款登记仍然成立（Rust 侧每款 1–10 s）
    3. redline_check         eraTW 主语料红线（峰值 ~9 GB，25–55 s + 编译）
    4. validate_port --all   15 款声明闸（最贵，默认关，--with-validate 打开）

用法（仓根）：

    python batch/gates.py                 # 1+2+3
    python batch/gates.py --fast          # 只跑 1
    python batch/gates.py --with-validate # 1+2+3+4

注意：跑之前自己关掉其它 JVM（`Get-Process java | Stop-Process`），否则红线那步可能 OOM。
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
PY = sys.executable


def run_step(name: str, argv: list[str], cwd: Path) -> tuple[bool, float]:
    print('\n=== %s ===' % name, flush=True)
    print('$ %s' % ' '.join(argv), flush=True)
    started = time.time()
    proc = subprocess.run(argv, cwd=str(cwd))
    cost = time.time() - started
    ok = proc.returncode == 0
    print('=== %s：%s（%.1f s）===' % (name, 'PASS' if ok else 'FAIL(%d)' % proc.returncode, cost),
          flush=True)
    return ok, cost


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description='改动后必跑的组合闸')
    ap.add_argument('--fast', action='store_true', help='只跑 manifest 自洽')
    ap.add_argument('--with-validate', action='store_true', help='追加 15 款声明闸（最贵）')
    args = ap.parse_args(argv)

    steps: list[tuple[str, list[str]]] = [
        ('1. manifest 自洽', [PY, str(REPO / 'batch' / 'manifest.py'), '--check']),
    ]
    if not args.fast:
        steps.append(('2. 对拍登记审计', [PY, str(REPO / 'batch' / 'parity_audit.py')]))
        steps.append(('3. eraTW 红线', [PY, str(REPO / 'batch' / 'redline_check.py')]))
    if args.with_validate:
        steps.append(('4. 15 款声明闸', [PY, str(REPO / 'batch' / 'validate_port.py'), '--all']))

    total = 0.0
    for name, cmd in steps:
        ok, cost = run_step(name, cmd, REPO)
        total += cost
        if not ok:
            print('\n[gates] 结论：FAIL（停在 %s，累计 %.1f s）' % (name, total), file=sys.stderr)
            return 1
    print('\n[gates] 结论：PASS（%d 步，累计 %.1f s）' % (len(steps), total))
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
