#!/usr/bin/env python3
"""把「慢轨编译器」打成两份可下载的 zip，并生成 ep-cli / 桌面壳认的 toolchain.json。

产物（默认 dist/toolchain/）：
    jre.zip          jlink 出来的精简 JRE（根目录就是 bin/ lib/ ...）
    erbcc.zip        :tools:erbcc 的 installDist（根目录同样是 bin/ lib/ ...）
    toolchain.json   清单：id / kind=zip / size / sha256 / url

用法：
    python devtools/build_toolchain.py
    python devtools/build_toolchain.py --base-url https://example.com/eraporter/toolchain/1.0.0/
    python devtools/build_toolchain.py --skip-build      # 复用上次 installDist 的产物

注意：JDK 必须是带 jlink 的完整 JDK（build-tools 里的 JRE 不行）。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
KOTERA = REPO / "Kotera"
INSTALL_DIST = KOTERA / "tools" / "erbcc" / "build" / "install" / "erbcc"

# 编译器只在命令行里跑，不碰 AWT / JDBC，模块给到「Kotlin 运行时够用」即可。
# 每多一个模块就是几百 KB~几 MB 的下载量（java.desktop 一个就 10 MB），所以宁缺勿滥，
# 缺模块会以 ClassNotFound 立刻炸出来，加回来只改这一行。
MODULES = [
    "java.base",
    "java.logging",
    "java.xml",
    "jdk.unsupported",
]


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def zip_dir(src: Path, out_zip: Path) -> None:
    """把 src 的内容打到 zip 根上（不带 src 这一层）。"""
    if out_zip.exists():
        out_zip.unlink()
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in sorted(src.rglob("*")):
            if p.is_file():
                z.write(p, p.relative_to(src).as_posix())


def run(cmd: list[str], cwd: Path) -> None:
    print("+", " ".join(cmd), f"(cwd={cwd})")
    r = subprocess.run(cmd, cwd=str(cwd))
    if r.returncode != 0:
        sys.exit(f"命令失败（{r.returncode}）：{cmd[0]}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(REPO / "studio" / "resources" / "toolchain"))
    ap.add_argument("--jdk", default=os.environ.get("JAVA_HOME", ""))
    ap.add_argument("--base-url", default="")
    ap.add_argument("--skip-build", action="store_true")
    ap.add_argument("--version", default="1.0.0")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    if not args.skip_build:
        gradlew = KOTERA / ("gradlew.bat" if os.name == "nt" else "gradlew")
        run([str(gradlew), ":tools:erbcc:installDist"], KOTERA)

    if not INSTALL_DIST.is_dir():
        sys.exit(f"没找到 installDist 产物：{INSTALL_DIST}\n先跑一次 gradlew :tools:erbcc:installDist")

    jdk = Path(args.jdk) if args.jdk else None
    if not jdk or not (jdk / "bin" / ("jlink.exe" if os.name == "nt" else "jlink")).is_file():
        sys.exit("找不到 jlink：请用 --jdk 指定一个完整 JDK 17 的目录（或设 JAVA_HOME）")

    jre_dir = out / "jre"
    if jre_dir.exists():
        shutil.rmtree(jre_dir)
    jlink = jdk / "bin" / ("jlink.exe" if os.name == "nt" else "jlink")
    run(
        [
            str(jlink),
            "--add-modules",
            ",".join(MODULES),
            "--strip-debug",
            "--no-man-pages",
            "--no-header-files",
            # JDK 17 只认 0/1/2；JDK 21+ 才是 zip-6 那一档。
            "--compress=2",
            "--output",
            str(jre_dir),
        ],
        REPO,
    )

    jre_zip = out / "jre.zip"
    erbcc_zip = out / "erbcc.zip"
    zip_dir(jre_dir, jre_zip)

    # erbcc 落盘时会算 compiler-digest，判据是 core-vm / erbcc 的 **Kotlin 源码树**。
    # 发布出去的编译器旁边没有仓库，所以把这两棵源码树原样塞进 zip，
    # 运行时把工作目录设到 <erbcc>/repo 就能算出来（只多几 MB，换来「脱离仓库也能编译」）。
    stage = out / "erbcc-stage"
    if stage.exists():
        shutil.rmtree(stage)
    shutil.copytree(INSTALL_DIST, stage)
    repo_stage = stage / "repo"
    for rel in ("core-vm/src/main/kotlin", "tools/erbcc/src/main/kotlin"):
        shutil.copytree(KOTERA / rel, repo_stage / rel)
    zip_dir(stage, erbcc_zip)

    base = args.base_url.rstrip("/") + "/" if args.base_url else ""
    manifest = {
        "version": args.version,
        "packages": [
            {
                "id": "jre",
                "kind": "zip",
                "url": f"{base}jre.zip",
                "mirrors": [],
                "size": jre_zip.stat().st_size,
                "sha256": sha256_of(jre_zip),
            },
            {
                "id": "erbcc",
                "kind": "zip",
                "url": f"{base}erbcc.zip",
                "mirrors": [],
                "size": erbcc_zip.stat().st_size,
                "sha256": sha256_of(erbcc_zip),
            },
        ],
    }
    (out / "toolchain.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    total = jre_zip.stat().st_size + erbcc_zip.stat().st_size
    print()
    print(f"jre.zip     {jre_zip.stat().st_size / 1048576:8.1f} MB")
    print(f"erbcc.zip   {erbcc_zip.stat().st_size / 1048576:8.1f} MB")
    print(f"合计        {total / 1048576:8.1f} MB")
    print(f"清单        {out / 'toolchain.json'}")
    if not base:
        print("提示：没给 --base-url，清单里的 url 是相对路径，发布时记得改成真实地址。")


if __name__ == "__main__":
    main()
