#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""make_release.py — 把 out/*/*.apk + out/MANIFEST.tsv + 安装说明 发成一个 GitHub Release

## 为什么用 REST 而不是 gh release create
本机 github.com:443 被阻断，git/HTTPS clone 类操作全超时；但 api.github.com 与
uploads.github.com 可达（实测 200/302）。Release 的资产上传必须打到
uploads.github.com，所以这里直接走 REST：

    GET    /releases/tags/<tag>            (复用已有 release)
    POST   /releases                       (不存在才建，body = 双语说明草稿)
    GET    /releases/<id>/assets           (幂等比对)
    POST   <upload_url>?name=&label=       (application/octet-stream 流式上传)
    DELETE /releases/assets/<asset_id>     (同名但内容变了才删了重传)

## 幂等
* Release 已存在（同 tag）就复用，不重复创建。
* 同名资产已存在且 size + sha256(digest) 一致 -> 跳过（identical）。
* 同名资产存在但内容不同 -> 删掉再传，并记录 replaced。
* --only NAME[,NAME|ID] 只处理指定资产，用于单个资产失败后的定点重试
  （不影响其它资产，也不会重建 release）。

## 安全闸
* 默认总上传量上限 300 MiB（--max-total-bytes 可调）；超过直接 exit 2，
  必须显式 --allow-large 才继续 —— 防止手滑把 1.2 GB 一次性怼上去。
* --dry-run 只打印资产清单/大小/sha256 与 release 计划，不发任何写请求。
* 本脚本只读 out/ 与 MANIFEST.tsv，绝不修改 APK 或 out/ 里的既有证据。

## 用法
    # 生成说明草稿（不联网写）
    python devtools/make_release.py --repo Poboking/EraPorter --tag v1.0.0-batch-20261210 \
        --notes-only --notes-out C:\DSH\tmp-release-notes.md

    # 端到端验证：只传 MANIFEST.tsv + eraAV 一个 APK
    python devtools/make_release.py --repo Poboking/EraPorter --tag v1.0.0-batch-20261210 \
        --only MANIFEST.tsv,eraAV-1.0.1+2-b53a038-dirty-full-c98f73cb.apk

    # 定点重试单个资产
    python devtools/make_release.py --repo Poboking/EraPorter --tag v1.0.0-batch-20261210 \
        --only MANIFEST.tsv

    # 全量（1.2 GB）—— 需要显式放行
    python devtools/make_release.py --repo Poboking/EraPorter --tag v1.0.0-batch-20261210 \
        --allow-large

## 参数
    --repo OWNER/NAME       目标仓库（必填）
    --tag TAG               Release tag（必填）
    --title NAME            Release 标题，默认 "<tag> EraPorter Android Ports"
    --assets GLOB[,GLOB]    资产来源，默认 "out/*/*.apk,out/MANIFEST.tsv"
    --manifest FILE         MANIFEST.tsv 路径，用于交叉校验 sha256（默认 out/MANIFEST.tsv）
    --no-manifest-check     跳过 MANIFEST 交叉校验
    --notes-file FILE       用现成 markdown 当 body
    --notes-out FILE        把生成的草稿写到文件
    --only LIST             只处理列出的资产（名字或 asset id）
    --dry-run               只看计划
    --notes-only            只生成草稿
    --draft / --prerelease
    --update-body           使用已有 release 时也用草稿覆盖 body
    --max-total-bytes N     默认 314572800（300 MiB）
    --allow-large           取消总量闸
    --token / --proxy / --api-base / -v 同 gh_api_push.py
    --json-out FILE         机器可读结果

## 退出码
    0 成功 / 无需上传  1 通用错误  2 安全闸拒绝  3 鉴权失败
"""

import argparse
import glob
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gh_api_push import Api, PushError, log, human, resolve_token  # noqa: E402

FENCE = chr(96) * 3          # 三反引号：markdown 代码块围栏
DEFAULT_MAX_TOTAL = 300 * 1024 * 1024


# --------------------------------------------------------------------------
# 资产
# --------------------------------------------------------------------------
class Asset(object):
    def __init__(self, path):
        self.path = os.path.abspath(path)
        self.name = os.path.basename(self.path)
        self.size = os.path.getsize(self.path)
        self._sha = None

    @property
    def sha256(self):
        if self._sha is None:
            h = hashlib.sha256()
            with open(self.path, "rb") as f:
                for chunk in iter(lambda: f.read(1024 * 1024), b""):
                    h.update(chunk)
            self._sha = h.hexdigest()
        return self._sha


def expand_assets(patterns):
    out, seen = [], set()
    for pat in patterns:
        for p in sorted(glob.glob(pat)):
            if not os.path.isfile(p):
                continue
            a = Asset(p)
            if a.path in seen:
                continue
            seen.add(a.path)
            out.append(a)
    return out


def load_manifest(path):
    rows = {}
    if not path or not os.path.isfile(path):
        return rows
    with open(path, "r", encoding="utf-8") as f:
        header = f.readline().rstrip("\n").split("\t")
        idx = {k: i for i, k in enumerate(header)}
        for line in f:
            cols = line.rstrip("\n").split("\t")
            if len(cols) < len(header):
                cols += [""] * (len(header) - len(cols))
            apk = cols[idx["apk"]].strip()
            if not apk:
                continue
            rows[os.path.basename(apk)] = {
                "id": cols[idx["id"]],
                "game": cols[idx["game_name"]],
                "version": cols[idx["version"]],
                "sha256": cols[idx["sha256"]],
                "bytes": cols[idx["bytes"]],
                "status": cols[idx["status"]],
            }
    return rows


def cross_check(assets, manifest, strict):
    problems = []
    for a in assets:
        if not a.name.lower().endswith(".apk"):
            continue                      # MANIFEST.tsv 等非 APK 资产不在清单里
        row = manifest.get(a.name)
        if not row:
            problems.append("MANIFEST 里没有 %s" % a.name)
            continue
        if row.get("sha256") and row["sha256"] != a.sha256:
            problems.append("sha256 不一致 %s: MANIFEST=%s 磁盘=%s"
                            % (a.name, row["sha256"][:16], a.sha256[:16]))
        if row.get("bytes") and row["bytes"] != str(a.size):
            problems.append("字节数不一致 %s: MANIFEST=%s 磁盘=%d"
                            % (a.name, row["bytes"], a.size))
    for p in problems:
        log("[manifest] " + p)
    if problems and strict:
        raise PushError("MANIFEST 交叉校验失败（%d 条），加 --no-manifest-check 可跳过"
                        % len(problems), 2)
    return problems


# --------------------------------------------------------------------------
# 说明草稿（中英双语：下载 / 安装 / 校验）
# --------------------------------------------------------------------------
def code_block(body, lang=""):
    return FENCE + lang + "\n" + body + "\n" + FENCE


def build_notes(tag, assets, manifest, repo_url):
    apks = [a for a in assets if a.name.lower().endswith(".apk")]
    extras = [a for a in assets if not a.name.lower().endswith(".apk")]
    total = sum(a.size for a in assets)
    lines = []
    add = lines.append

    add("# EraPorter Android 端口 %s / EraPorter Android Ports %s" % (tag, tag))
    add("")
    add("本次发布包含 **%d 个 APK**（合计 %s）+ 文档/校验清单。"
        % (len(apks), human(total)))
    add("This release ships **%d APKs** (%s in total) plus documentation and checksums."
        % (len(apks), human(total)))
    add("")
    add("## 一、下载 / Download")
    add("")
    add("| 游戏 / Game | 版本 / Version | 包名 / Package | 大小 / Size | 文件 / File |")
    add("| --- | --- | --- | --- | --- |")
    for a in apks:
        row = manifest.get(a.name, {})
        add("| %s | %s | %s | %s | [%s](%s/releases/download/%s/%s) |" % (
            row.get("game") or "-", row.get("version") or "-",
            row.get("id") and ("com.eraporter." + row["id"]) or "-",
            human(a.size), a.name, repo_url, tag, urllib.parse.quote(a.name)))
    for a in extras:
        add("| 清单 / Manifest | - | - | %s | [%s](%s/releases/download/%s/%s) |"
            % (human(a.size), a.name, repo_url, tag, urllib.parse.quote(a.name)))
    add("")
    add("资产也可用 API 拉取 / Assets are also reachable through the API:")
    add(code_block(
        "curl -L -H \"Authorization: Bearer $GITHUB_TOKEN\" \\\n"
        "  https://api.github.com/repos/%s/releases/tags/%s"
        % (repo_url.split("github.com/")[-1], tag), "bash"))
    add("")
    add("## 二、安装 / Install")
    add("")
    add("1. 需要 Android 8.0（API 26）及以上；个别端口标 em_ee_1824_v22 的引擎档要求更低，"
        "见 MANIFEST.tsv 的 engine_profile 列。")
    add("2. 下载对应 APK 后，在系统设置里允许「安装未知来源应用」，或直接用 adb：")
    add(code_block("adb install -r <file>.apk", "bash"))
    add("3. 首次启动会解压游戏资源（约 1-3 分钟，视机型）；请确保剩余空间大于 APK 体积的 2 倍。")
    add("4. 存档默认在应用私有目录，卸载会清除；需要迁移请先备份。")
    add("")
    add("English: Android 8.0 (API 26)+ is required. Enable unknown sources or use "
        "adb install -r to sideload. The first launch unpacks game assets (1-3 min). "
        "Saves live in app-private storage and are removed on uninstall - back them up first.")
    add("")
    add("## 三、校验 / Verify")
    add("")
    add("先比对 sha256（与 MANIFEST.tsv 同源）/ Compare sha256 first:")
    sums = "\n".join("%s  %s" % (a.sha256, a.name) for a in assets)
    add(code_block(sums, "text"))
    add("")
    add("Linux / macOS / Windows PowerShell:")
    add(code_block("sha256sum -c SHASUMS.txt\n"
                   "Get-FileHash .\\<file>.apk -Algorithm SHA256", "bash"))
    add("")
    add("再验签名（APK 未被二次打包）/ Then verify the signature:")
    add(code_block("apksigner verify --print-certs --verbose <file>.apk", "bash"))
    add("")
    add("签名证书主体应为 EraPorter 发布证书；apksigner verify 通过说明 APK 的 "
        "v1/v2/v3 签名完整且未被篡改。")
    add("Expected signer is the EraPorter release certificate; a passing "
        "apksigner verify means the v1/v2/v3 signatures are intact.")
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------
# Release / 资产同步
# --------------------------------------------------------------------------
def get_release(api, repo, tag):
    try:
        return api.req("GET", "/repos/%s/releases/tags/%s" % (repo, urllib.parse.quote(tag)))
    except PushError as e:
        if "HTTP 404" in str(e):
            return None
        raise


def find_release(api, repo, tag):
    """返回 (release|None, 重复项列表)。

    注意：/releases/tags/<tag> 对 draft release 一律 404（draft 的 html_url 还是
    untagged-xxxx），所以必须再扫一遍 /releases 列表按 tag_name 命中，否则每次
    重跑都会新建一个 draft。
    """
    rel = get_release(api, repo, tag)
    if rel is not None:
        return rel, []
    matches, page = [], 1
    while True:
        part = api.req("GET", "/repos/%s/releases?per_page=100&page=%d" % (repo, page))
        matches.extend(r for r in part if r.get("tag_name") == tag)
        if len(part) < 100:
            break
        page += 1
    if not matches:
        return None, []
    matches.sort(key=lambda r: (str(r.get("created_at") or ""), r.get("id") or 0))
    return matches[-1], matches[:-1]


def create_release(api, repo, tag, title, body, draft, prerelease, target):
    payload = {"tag_name": tag, "name": title, "body": body,
               "draft": draft, "prerelease": prerelease, "generate_release_notes": False}
    if target:
        payload["target_commitish"] = target
    rel = api.req("POST", "/repos/%s/releases" % repo, body=payload, expect=(201,))
    log("[release] 已创建 release id=%s tag=%s url=%s" % (rel["id"], tag, rel["html_url"]))
    return rel


def list_assets(api, repo, release_id):
    out = []
    page = 1
    while True:
        part = api.req("GET", "/repos/%s/releases/%s/assets?per_page=100&page=%d"
                       % (repo, release_id, page))
        out.extend(part)
        if len(part) < 100:
            break
        page += 1
    return out


def cmp_asset(local, remote):
    """返回 (identical|replace, 说明)"""
    if remote.get("size") != local.size:
        return "replace", "size %s != %s" % (remote.get("size"), local.size)
    digest = (remote.get("digest") or "").strip().lower()
    if digest.startswith("sha256:"):
        if digest.split(":", 1)[1] == local.sha256:
            return "identical", "size+digest 命中"
        return "replace", "digest %s.. != %s.." % (digest.split(":", 1)[1][:16],
                                                   local.sha256[:16])
    return "identical", "size 命中（远端未返回 digest）"


def upload_asset(api, upload_url, asset, timeout=3600, retries=3):
    base = upload_url.split("{")[0]
    url = (base + "?name=" + urllib.parse.quote(asset.name)
           + "&label=" + urllib.parse.quote(asset.name))
    headers = {
        "Authorization": "Bearer " + api.token,
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "dsh-make-release/1.0",
        "Content-Type": "application/octet-stream",
        "Content-Length": str(asset.size),
    }
    last = None
    for attempt in range(retries):
        t0 = time.time()
        try:
            with open(asset.path, "rb") as fh:
                req = urllib.request.Request(url, data=fh, headers=headers, method="POST")
                with api.opener.open(req, timeout=timeout) as resp:
                    payload = json.loads(resp.read().decode("utf-8"))
            dt = max(1e-6, time.time() - t0)
            return payload, dt
        except urllib.error.HTTPError as e:
            text = e.read().decode("utf-8", "replace")
            if e.code in (429, 500, 502, 503, 504) and attempt < retries - 1:
                wait = 2 ** attempt
                log("[upload] %s -> %d，%ds 后重试 (%d/%d): %s"
                    % (asset.name, e.code, wait, attempt + 1, retries, text[:200]))
                time.sleep(wait)
                last = e
                continue
            raise PushError("上传 %s 失败 HTTP %d: %s" % (asset.name, e.code, text[:600]), 1)
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            if attempt < retries - 1:
                wait = 2 ** attempt
                log("[upload] %s 网络错误 %s，%ds 后重试 (%d/%d)"
                    % (asset.name, e, wait, attempt + 1, retries))
                time.sleep(wait)
                last = e
                continue
            raise PushError("上传 %s 网络错误: %s" % (asset.name, e), 1)
    raise PushError("上传 %s 重试耗尽: %s" % (asset.name, last), 1)


def delete_asset(api, repo, asset_id):
    api.req("DELETE", "/repos/%s/releases/assets/%s" % (repo, asset_id), expect=(204, 200))


# --------------------------------------------------------------------------
# main
# --------------------------------------------------------------------------
def main(argv=None):
    ap = argparse.ArgumentParser(
        description="把 out 下的 APK 发成 GitHub Release（纯 REST，不依赖 gh）")
    ap.add_argument("--repo", required=True)
    ap.add_argument("--tag", required=True)
    ap.add_argument("--title", default=None)
    ap.add_argument("--assets", default="out/*/*.apk,out/MANIFEST.tsv")
    ap.add_argument("--manifest", default="out/MANIFEST.tsv")
    ap.add_argument("--no-manifest-check", action="store_true")
    ap.add_argument("--notes-file", default=None)
    ap.add_argument("--notes-out", default=None)
    ap.add_argument("--only", default=None)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--notes-only", action="store_true")
    ap.add_argument("--draft", action="store_true")
    ap.add_argument("--prerelease", action="store_true")
    ap.add_argument("--publish", action="store_true",
                    help="把已存在的 draft release 转为已发布（PATCH draft=false）")
    ap.add_argument("--update-body", action="store_true")
    ap.add_argument("--target", default=None, help="target_commitish（建 release 时）")
    ap.add_argument("--max-total-bytes", type=int, default=DEFAULT_MAX_TOTAL)
    ap.add_argument("--allow-large", action="store_true")
    ap.add_argument("--token", default=None)
    ap.add_argument("--proxy", default=None)
    ap.add_argument("--api-base", default="https://api.github.com")
    ap.add_argument("--json-out", default=None)
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args(argv)

    assets = expand_assets([p.strip() for p in args.assets.split(",") if p.strip()])
    if not assets:
        raise PushError("没有匹配到任何资产: %s" % args.assets, 1)

    only = [x.strip() for x in (args.only or "").split(",") if x.strip()]
    if only:
        selected = [a for a in assets if a.name in only]
        if not selected:
            # 可能给的是 asset id：先按全量计划走，等拿到 release 资产表再匹配
            log("[release] --only 未按文件名命中，按 asset id 在远端匹配")
            selected = list(assets)
    else:
        selected = list(assets)

    manifest = load_manifest(args.manifest)
    if not args.no_manifest_check:
        cross_check(selected, manifest, True)

    repo_url = "https://github.com/" + args.repo
    title = args.title or "%s EraPorter Android Ports" % args.tag
    if args.notes_file:
        body = open(args.notes_file, encoding="utf-8").read()
    else:
        body = build_notes(args.tag, selected, manifest, repo_url)
    if args.notes_out:
        with open(args.notes_out, "w", encoding="utf-8") as f:
            f.write(body)
        print("[release] 说明草稿已写入 %s（%d 字符）" % (args.notes_out, len(body)))

    total = sum(a.size for a in selected)
    print("[release] tag=%s 资产 %d 个，合计 %s (%d B)"
          % (args.tag, len(selected), human(total), total))
    if total > args.max_total_bytes and not args.allow_large:
        msg = ["拒绝：本次总上传 %s 超过安全闸 %s。"
               % (human(total), human(args.max_total_bytes)),
               "1.2 GB 级全量分发请确认上行带宽后加 --allow-large（或用 --only 分批）。"]
        raise PushError("\n".join(msg), 2)

    if args.notes_only:
        print("[release] --notes-only：只生成草稿，未联网写。")
        if not args.notes_out:
            print(body)
        return 0

    token = resolve_token(args.token)
    proxy = (args.proxy or os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
             or os.environ.get("HTTP_PROXY") or os.environ.get("ALL_PROXY"))
    api = Api(token, api_base=args.api_base, proxy=proxy, verbose=args.verbose)

    plan = []
    for a in selected:
        row = manifest.get(a.name, {})
        plan.append({"asset": a, "game": row.get("game", ""), "version": row.get("version", "")})

    if args.dry_run:
        print("[release] --dry-run 计划（不发任何写请求）：")
        rel, dups = find_release(api, args.repo, args.tag)
        print("[release] release 是否存在: %s"
              % ("已存在 id=%s draft=%s" % (rel["id"], rel.get("draft")) if rel
                 else "不存在（将创建）"))
        if dups:
            print("[release] 警告：同 tag 还有 %d 个重复 release: %s"
                  % (len(dups), ", ".join(str(d["id"]) for d in dups)))
        remote = {}
        if rel:
            for r in list_assets(api, args.repo, rel["id"]):
                remote[r["name"]] = r
        for p in plan:
            a = p["asset"]
            mark = "new"
            if a.name in remote:
                mark, _ = cmp_asset(a, remote[a.name])
            print("  %-9s %10s  %-62s %s  sha256=%s" % (
                mark, human(a.size), a.name, p["game"] or "-", a.sha256[:16]))
        return 0

    rel, dups = find_release(api, args.repo, args.tag)
    if dups:
        log("[release] 警告：同 tag 存在 %d 个重复 release（id: %s），本次复用最新的 %s；"
            "多余的请手动 DELETE /releases/<id>：%s"
            % (len(dups), ", ".join(str(d["id"]) for d in dups), rel["id"],
               ", ".join(str(d["id"]) for d in dups)))
    created = False
    if rel is None:
        rel = create_release(api, args.repo, args.tag, title, body,
                             args.draft, args.prerelease, args.target)
        created = True
    else:
        log("[release] 复用已有 release id=%s url=%s" % (rel["id"], rel["html_url"]))
        patch = {}
        if args.update_body:
            patch["body"] = body
        if args.publish and rel.get("draft"):
            patch["draft"] = False
        if patch:
            api.req("PATCH", "/repos/%s/releases/%s" % (args.repo, rel["id"]), body=patch)
            log("[release] 已 PATCH release: %s" % ", ".join(sorted(patch)))

    remote = {}
    for r in list_assets(api, args.repo, rel["id"]):
        remote[r["name"]] = r

    results = []
    for p in plan:
        a = p["asset"]
        cur = remote.get(a.name)
        if only:
            wanted = a.name in only or (cur is not None and str(cur.get("id")) in only)
            if not wanted:
                results.append({"name": a.name, "action": "filtered-out",
                                "size": a.size, "sha256": a.sha256})
                continue
        if cur is not None:
            verdict, why = cmp_asset(a, cur)
            if verdict == "identical":
                log("[asset] 跳过 %s（%s）" % (a.name, why))
                results.append({"name": a.name, "action": "skipped-identical",
                                "size": a.size, "sha256": a.sha256,
                                "asset_id": cur["id"],
                                "url": cur.get("browser_download_url")})
                continue
            log("[asset] 同名但内容不同，删除重传 %s（%s）" % (a.name, why))
            delete_asset(api, args.repo, cur["id"])
        log("[asset] 上传 %s（%s, sha256=%s）" % (a.name, human(a.size), a.sha256[:16]))
        payload, dt = upload_asset(api, rel["upload_url"], a)
        rate = a.size / dt / (1024.0 * 1024.0)
        print("  -> %s  %s  %.2f s  %.2f MiB/s  id=%s"
              % (payload["name"], human(payload["size"]), dt, rate, payload["id"]))
        results.append({"name": a.name, "action": "uploaded", "size": a.size,
                        "sha256": a.sha256, "asset_id": payload["id"],
                        "seconds": round(dt, 2), "mib_per_s": round(rate, 2),
                        "url": payload.get("browser_download_url")})

    final = {r["name"]: r for r in list_assets(api, args.repo, rel["id"])}
    print("[release] 复核远端资产清单：")
    verify_ok = True
    for p in plan:
        a = p["asset"]
        r = final.get(a.name)
        if r is None:
            print("  MISSING  %s" % a.name)
            verify_ok = False
            continue
        digest = (r.get("digest") or "").lower()
        ok = r["size"] == a.size and (not digest.startswith("sha256:")
                                      or digest.split(":", 1)[1] == a.sha256)
        verify_ok = verify_ok and ok
        print("  %-8s %10s  %-58s %s" % ("OK" if ok else "MISMATCH", human(a.size),
                                         a.name, (r.get("digest") or "digest=n/a")[:23]))
    up = [r for r in results if r["action"] == "uploaded"]
    if up:
        tb = sum(r["size"] for r in up)
        tt = sum(r["seconds"] for r in up)
        print("[release] 本次上传 %d 个，%s，合计 %.2f s，平均 %.2f MiB/s"
              % (len(up), human(tb), tt, tb / tt / (1024.0 * 1024.0)))

    result = {"repo": args.repo, "tag": args.tag, "release_id": rel["id"],
              "release_url": rel["html_url"], "created": created,
              "assets": results, "verify_ok": verify_ok,
              "total_bytes_planned": total}
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        print("[release] 结果已写入 %s" % args.json_out)
    print("[release] %s" % ("DONE" if verify_ok else "有资产未落位，请用 --only 重试"))
    return 0 if verify_ok else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except PushError as e:
        log("[release] ERROR(%d) %s" % (getattr(e, "code", 1), e))
        sys.exit(getattr(e, "code", 1))
    except KeyboardInterrupt:
        sys.exit(130)
