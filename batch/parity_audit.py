#!/usr/bin/env python3
"""对拍登记审计：用**当前** erbcc.exe 把 `batch/rust-parity.tsv` 里每一行重新编一遍，
逐件比 sha256。

为什么要它：登记闸（`build_all.check_rust_parity`）只在**出包时**生效；平时改了编译器但没出包，
登记表可能已经悄悄失效（上一轮 eraTW 红线就是这么被发现的）。这条命令把「8 款登记仍然成立」
变成一条可随时跑的自检，和 `batch/redline_check.py`（主语料红线）配套。

用法（仓根）：

    python batch/parity_audit.py                 # 全部登记行
    python batch/parity_audit.py --only eraav,erafl
    python batch/parity_audit.py --keep          # 保留产物排障
    python batch/parity_audit.py --only erafl --dual   # 连 Kotlin 腿一起跑，比「两腿是否仍逐字节等」

口径：
- 语料根取 `batch/games.tsv` 的 `game_root`；该目录下要有 `ERB/`；
- 键表走 `build_all.ensure_rust_keytable`（与出包同一条路径，缺就现场冻结）；
- 三个缓存强制关，否则会读到陈旧 meta 给出假绿/假红；
- 登记行 note 里注明需要 staging（声明式补丁后）的 port 默认 SKIP，用 `--include-staging` 才跑；
- `--dual`：登记表只钉住「Rust 某一版产物」——它证明的是**稳定性**，不是「与 Kotlin 腿语义仍等」。
  加这个开关后同一语料再跑一遍 Kotlin 腿（要 `JAVA_HOME` 与 `:tools:erbcc:installDist`），
  `erbc / meta / stmt.idx / manifest` 四件逐字节比；任何一件不同即判 FAIL。
  「`program.meta` 的 `param-defaults` 段已收口」这类结论该由它复验，而不是只跑 Rust 侧。
"""

from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'batch'))

import build_all as ba  # noqa: E402  —— 复用选腿/键表/编译命令，避免第二份口径

ARTIFACTS = ('program.erbc', 'program.meta', 'program.stmt.idx')
# `--dual` 的四件：前三件是登记口径，`manifest.txt` 只在本处两腿互比（它含产物字节数，
# 任一件变字节都会连带变，是「四件套」这个词的来源）。
DUAL_ARTIFACTS = ARTIFACTS + ('manifest.txt',)


def kotlin_cli_path(repo: Path) -> Path:
    return repo / 'Kotera' / 'tools' / 'erbcc' / 'build' / 'install' / 'erbcc' / 'bin' / (
        'erbcc.bat' if os.name == 'nt' else 'erbcc')


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def read_registry(path: Path) -> list[dict]:
    rows: list[dict] = []
    for raw in path.read_text(encoding='utf-8').splitlines():
        line = raw.strip()
        if not line or line.startswith('#'):
            continue
        cols = line.split('\t')
        if cols[0] == 'id' or len(cols) < 6:
            continue
        rows.append({
            'id': cols[0], 'profile': cols[1],
            'program.erbc': cols[2], 'program.meta': cols[3],
            'program.stmt.idx': cols[4],
            # 第 6 列是 verified_at 日期，第 7 列起才是备注 ⇒ 备注要拼起来，否则「需 staging」判不出来
            'note': ' '.join(cols[5:]),
        })
    return rows


def read_game_roots(path: Path) -> dict[str, str]:
    roots: dict[str, str] = {}
    lines = path.read_text(encoding='utf-8').splitlines()
    header = lines[0].split('\t')
    idx_id, idx_root = header.index('id'), header.index('game_root')
    for raw in lines[1:]:
        if not raw.strip():
            continue
        cols = raw.split('\t')
        if len(cols) <= max(idx_id, idx_root):
            continue
        roots[cols[idx_id]] = cols[idx_root]
    return roots


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description='对拍登记审计（当前二进制 vs 登记表）')
    ap.add_argument('--registry', default=str(REPO / 'batch' / 'rust-parity.tsv'))
    ap.add_argument('--games', default=str(REPO / 'batch' / 'games.tsv'))
    ap.add_argument('--only', default='', help='逗号分隔的 port id')
    ap.add_argument('--keep', action='store_true')
    ap.add_argument('--include-staging', action='store_true')
    ap.add_argument('--dual', action='store_true',
                    help='同语料再跑 Kotlin 腿，四件逐字节互比（要 JAVA_HOME 与 :tools:erbcc:installDist）')
    ap.add_argument('--kotlin-leg', default='', metavar='PATH',
                    help='Kotlin 腿 CLI 路径（缺省 Kotera/tools/erbcc/build/install/erbcc/bin/erbcc.bat）')
    ap.add_argument('--game-root-base', default=ba.DEFAULT_GAME_ROOT_BASE,
                    help='games.tsv 里 game_root 为相对路径时的基目录（与出包同一个常量）')
    args = ap.parse_args(argv)

    rows = read_registry(Path(args.registry))
    roots = read_game_roots(Path(args.games))
    if args.only:
        want = {s.strip() for s in args.only.split(',') if s.strip()}
        rows = [r for r in rows if r['id'] in want]
    if not rows:
        print('[parity] 登记表里没有可审计的行', file=sys.stderr)
        return 2

    exe = ba.rust_exe(REPO)
    if not exe.is_file():
        print('[parity] 找不到 erbcc.exe：%s' % exe, file=sys.stderr)
        return 2
    env = dict(os.environ)
    for k in ('ERBCC_META_SCAN_CACHE', 'ERBCC_PARSE_CACHE', 'ERBCC_DIM_CTX_CACHE'):
        env[k] = '0'
    kotlin_cli = None
    if args.dual:
        kotlin_cli = Path(args.kotlin_leg) if args.kotlin_leg else kotlin_cli_path(REPO)
        if not kotlin_cli.is_file():
            print('[parity] --dual 需要 Kotlin 腿 CLI：缺 %s' % kotlin_cli, file=sys.stderr)
            print('[parity]   先跑：gradlew :tools:erbcc:installDist', file=sys.stderr)
            return 2
        if not env.get('JAVA_HOME'):
            print('[parity] --dual 需要 JAVA_HOME（Kotlin 腿启动脚本要它）', file=sys.stderr)
            return 2

    bad = 0
    audited = 0
    for row in rows:
        pid = row['id']
        if 'staging' in row['note'].lower() and not args.include_staging:
            print('[parity] SKIP %-15s （登记行注明需 staging；--include-staging 才跑）' % pid)
            continue
        root = roots.get(pid)
        if not root:
            print('[parity] SKIP %-15s （games.tsv 没有该 id）' % pid)
            continue
        corpus = ba.resolve_game_root(Path(args.game_root_base), root) / 'ERB'
        if not corpus.is_dir():
            print('[parity] SKIP %-15s （语料根缺 ERB/：%s）' % (pid, corpus))
            continue
        # 键表：与出包同一条路径（缺就现场冻结）
        got_dir, why = ba.ensure_rust_keytable(REPO, corpus, env, None)
        if got_dir is None:
            print('[parity] FAIL %-15s 键表不可得：%s' % (pid, why), file=sys.stderr)
            bad += 1
            continue
        env['ERBCC_RS_DATA_DIR'] = str(got_dir)
        out_dir = Path(tempfile.mkdtemp(prefix='parity-audit-'))
        cmd = [str(exe), 'compile', '--corpus', str(corpus), '--out', str(out_dir),
               '--engine-profile', row['profile']]
        proc = subprocess.run(cmd, cwd=str(REPO / 'Kotera'), env=env,
                              capture_output=True, text=True, encoding='utf-8', errors='replace')
        if proc.returncode != 0:
            print('[parity] FAIL %-15s 编译 exit %d：%s'
                  % (pid, proc.returncode, (proc.stderr or '').strip().splitlines()[-1:]),
                  file=sys.stderr)
            bad += 1
            continue
        v1 = out_dir / 'erbc.v1'
        diffs = []
        for name in ARTIFACTS:
            p = v1 / name
            if not p.is_file():
                diffs.append('%s 缺席' % name)
                continue
            if sha256_of(p) != row[name]:
                diffs.append(name)
        if diffs:
            print('[parity] FAIL %-15s 与登记不符：%s' % (pid, ', '.join(diffs)), file=sys.stderr)
            bad += 1
        else:
            audited += 1
            print('[parity] OK   %-15s %s' % (pid, row['profile']))
        # 两腿互比：登记表钉住的是「Rust 稳定性」，这一支才回答「与 Kotlin 是否仍逐字节等」。
        if args.dual and not diffs:
            kdir = Path(tempfile.mkdtemp(prefix='parity-dual-'))
            kcmd = (['cmd', '/c', str(kotlin_cli)] if os.name == 'nt' else [str(kotlin_cli)])
            kcmd += ['compile', '--corpus', str(corpus), '--out', str(kdir),
                     '--mode', 'strict', '--foreign-corpus',
                     '--engine-profile', row['profile']]
            kproc = subprocess.run(kcmd, cwd=str(REPO / 'Kotera'), env=env,
                                   capture_output=True, text=True, encoding='utf-8', errors='replace')
            if kproc.returncode != 0:
                print('[parity] FAIL %-15s Kotlin 腿 exit %d：%s'
                      % (pid, kproc.returncode,
                         (kproc.stderr or '').strip().splitlines()[-1:]),
                      file=sys.stderr)
                bad += 1
            else:
                kv1 = kdir / 'erbc.v1'
                dual_diffs = []
                for name in DUAL_ARTIFACTS:
                    a, b = v1 / name, kv1 / name
                    if not a.is_file() or not b.is_file():
                        dual_diffs.append('%s 缺席' % name)
                        continue
                    if sha256_of(a) != sha256_of(b):
                        dual_diffs.append(name)
                if dual_diffs:
                    print('[parity] FAIL %-15s 两腿不等：%s' % (pid, ', '.join(dual_diffs)),
                          file=sys.stderr)
                    bad += 1
                else:
                    print('[parity] DUAL %-15s 四件逐字节等（erbc/meta/stmt.idx/manifest）' % pid)
                if not args.keep:
                    shutil.rmtree(kdir, ignore_errors=True)
                else:
                    print('[parity]      Kotlin 产物保留在 %s' % kdir)
        if not args.keep:
            shutil.rmtree(out_dir, ignore_errors=True)
        else:
            print('[parity]      产物保留在 %s' % out_dir)

    if bad:
        print('[parity] 结论：FAIL（%d 行与登记不符）' % bad, file=sys.stderr)
        return 1
    if audited == 0:
        print('[parity] 结论：未审计任何一行（语料根或 id 对不上）—— 这不算通过', file=sys.stderr)
        return 2
    print('[parity] 结论：PASS（%d 行全部成立）' % audited)
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
