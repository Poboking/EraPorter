#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""gh_api_push.py — 用 GitHub Git Data REST API 把本地工作树差异提交到远端（不依赖 git push）

## 为什么存在
本机网络：github.com:443 被阻断（git push / git ls-remote 在 21~23 s 后报
"Failed to connect to github.com:443"），但 api.github.com:443 正常（实测 HTTPS 200）。
本脚本把「本地工作树相对远端分支的差异」编译成一次 Git Data API 事务：

    POST /git/blobs        (base64，原始字节，二进制安全)
      -> POST /git/trees   (base_tree = 远端 tree，只带变更项，sha=null 表示删除)
      -> POST /git/commits (parents = [远端 head sha])
      -> PATCH /git/refs/heads/<branch>

纯标准库（urllib.request / json / base64 / hashlib），没有 gh CLI 也能跑。

## 安全模型（默认保守）
* 不写 .git：不改 HEAD、不建本地提交、不写本地对象库；git 只用于只读查询
  （ls-files / diff / hash-object --path 的过滤器哈希）。
* 前置一致性校验：GET refs/heads/<branch> -> GET commit -> GET trees?recursive=1，
  与本地文件集逐路径对比。远端有、本地没有的路径（别人推的增量、或本地误删）
  默认整单拒绝并打印清单，必须 --force 才继续 —— 避免把别人的提交抹掉。
* 单文件 > --max-blob-bytes（默认 50 MiB）直接报错退出（exit 2），不静默跳过。
* 空差异 -> 不建空提交，exit 0（幂等）。
* 文本一致性：受 core.autocrlf / .gitattributes 影响的文件先按 git 的 clean 过滤器
  归一化，并用 git hash-object --path 复核后上传，避免把 CRLF 原样写进远端 blob。

## 用法
    # 只看计划（不写远端）
    python devtools/gh_api_push.py --repo Poboking/EraPorter --worktree . --dry-run

    # 真推（分支必须已存在；不存在则从 --base 派生）
    python devtools/gh_api_push.py --repo Poboking/EraPorter --worktree . \
        --branch main --message "docs(compat): ..."

    # 本地目录只取 docs/ 内容，映射到远端 docs/ 前缀（常用于分片推送）
    python devtools/gh_api_push.py --repo O/N --worktree C:/stage/docs --remote-path docs

## 参数
    --repo OWNER/NAME     目标仓库（必填）
    --worktree DIR        本地工作树（必填；git 仓或普通目录都行）
    --branch NAME         目标分支，默认 main
    --remote-path PREFIX  本地文件 -> 远端前缀（默认空；本地相对路径即远端路径）
    --base NAME           目标分支不存在时从哪个分支派生，默认 main
    --message MSG         提交信息；默认自动生成且带 [api-push] 前缀
    --dry-run             只打印将上传的路径清单与字节数
    --force               允许「远端有、本地没有」的路径被删除（会打印清单）
    --include-untracked   纳入未被 .gitignore 忽略的新文件（git 仓专用）
    --include-submodules  允许提交 submodule gitlink 指针（默认跳过并提示）
    --max-blob-bytes N    单文件上限，默认 52428800（50 MiB）
    --token TOKEN         默认取 GITHUB_TOKEN，其次 gh auth token
    --proxy URL           默认读 HTTPS_PROXY / HTTP_PROXY / ALL_PROXY
    --api-base URL        默认 https://api.github.com（GHES 可改）
    --json-out FILE       写机器可读结果（commit/tree/ref/清单/字节数）
    -v/--verbose

## 退出码
    0 已提交 / 无需提交（幂等）
    1 通用错误（git 调用失败、API 4xx/5xx、网络）
    2 安全校验拒绝（远端独有路径 / 文件超限）
    3 鉴权失败（无 token / 401）
"""

import argparse
import base64
import hashlib
import json
import os
import posixpath
import subprocess
import sys
import time
import urllib.error
import urllib.request

DEFAULT_MAX_BLOB = 50 * 1024 * 1024
UA = "dsh-gh-api-push/1.0"


# --------------------------------------------------------------------------
# 基础工具
# --------------------------------------------------------------------------
class PushError(RuntimeError):
    def __init__(self, msg, code=1):
        super().__init__(msg)
        self.code = code


def log(msg):
    sys.stderr.write(msg + "\n")
    sys.stderr.flush()


def human(n):
    if n < 1024:
        return "%d B" % n
    if n < 1024 * 1024:
        return "%.1f KiB" % (n / 1024.0)
    return "%.1f MiB" % (n / (1024.0 * 1024.0))


def blob_sha_of_bytes(data):
    h = hashlib.sha1()
    h.update(b"blob %d\x00" % len(data))
    h.update(data)
    return h.hexdigest()


def git(args, cwd, allow_fail=False, timeout=300):
    p = subprocess.run(["git"] + args, cwd=cwd, capture_output=True, timeout=timeout)
    if p.returncode != 0 and not allow_fail:
        raise PushError("git %s 失败(%d): %s" % (
            " ".join(args), p.returncode, p.stderr.decode("utf-8", "replace").strip()))
    return p


def split_z(raw):
    return [x for x in raw.split(b"\x00") if x]


# --------------------------------------------------------------------------
# GitHub REST 客户端
# --------------------------------------------------------------------------
class Api(object):
    def __init__(self, token, api_base="https://api.github.com", proxy=None, verbose=False,
                 timeout=120, retries=5):
        self.token = token
        self.base = api_base.rstrip("/")
        self.verbose = verbose
        self.timeout = timeout
        self.retries = retries
        handlers = []
        if proxy:
            handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
        self.opener = urllib.request.build_opener(*handlers)

    def _url(self, path):
        if path.startswith("http"):
            return path
        return self.base + path

    def req(self, method, path, body=None, expect=(200, 201, 204), raw=False):
        url = self._url(path)
        data = None
        headers = {
            "Authorization": "Bearer " + self.token,
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": UA,
        }
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        last = None
        for attempt in range(self.retries):
            req = urllib.request.Request(url, data=data, headers=headers, method=method)
            t0 = time.time()
            try:
                with self.opener.open(req, timeout=self.timeout) as resp:
                    payload = resp.read()
                    if self.verbose:
                        log("[api] %s %s -> %d (%d B, %.2fs)" % (
                            method, path.split("?")[0], resp.status, len(payload),
                            time.time() - t0))
                    if raw:
                        return payload
                    return json.loads(payload.decode("utf-8")) if payload.strip() else {}
            except urllib.error.HTTPError as e:
                payload = e.read()
                text = payload.decode("utf-8", "replace")
                if e.code in expect:
                    if raw:
                        return payload
                    return json.loads(text) if text.strip() else {}
                if e.code == 401 or (e.code == 403 and "Bad credentials" in text):
                    raise PushError("鉴权失败 (%d): %s" % (e.code, text[:400]), 3)
                retriable = e.code in (429, 500, 502, 503, 504)
                wait = _retry_after(e.headers, attempt)
                if retriable and attempt < self.retries - 1:
                    log("[api] %s %s -> %d，%.1fs 后重试 (%d/%d): %s" % (
                        method, path.split("?")[0], e.code, wait, attempt + 1,
                        self.retries, text[:160]))
                    time.sleep(wait)
                    last = e
                    continue
                raise PushError("%s %s -> HTTP %d\n%s" % (
                    method, path.split("?")[0], e.code, text[:1500]), 1)
            except (urllib.error.URLError, TimeoutError, OSError) as e:
                wait = _retry_after(None, attempt)
                if attempt < self.retries - 1:
                    log("[api] %s %s 网络错误 %s，%.1fs 后重试 (%d/%d)" % (
                        method, path.split("?")[0], e, wait, attempt + 1, self.retries))
                    time.sleep(wait)
                    last = e
                    continue
                raise PushError("API 网络错误（github.com 被阻断时请确认走的是 api.github.com）: %s"
                                % e, 1)
        raise PushError("API 重试耗尽: %s" % last, 1)


def _retry_after(headers, attempt):
    if headers is not None:
        ra = headers.get("Retry-After")
        if ra:
            try:
                return min(60.0, float(ra))
            except ValueError:
                pass
        if headers.get("X-RateLimit-Remaining") == "0":
            reset = headers.get("X-RateLimit-Reset")
            if reset:
                try:
                    return max(1.0, min(65.0, float(reset) - time.time()))
                except ValueError:
                    pass
    return min(16.0, 1.0 * (2 ** attempt))


# --------------------------------------------------------------------------
# GitHub Git Data
# --------------------------------------------------------------------------
def get_branch_sha(api, repo, branch):
    try:
        ref = api.req("GET", "/repos/%s/git/ref/heads/%s" % (repo, branch))
    except PushError as e:
        if "HTTP 404" in str(e) or "HTTP 409" in str(e):
            return None
        raise
    return ref.get("object", {}).get("sha")


def get_commit(api, repo, sha):
    return api.req("GET", "/repos/%s/git/commits/%s" % (repo, sha))


def get_tree_recursive(api, repo, tree_sha):
    """返回 {path: {"mode","sha","size","type"}}（自动跟进 truncated 子树）"""
    out = {}
    stack = [("", tree_sha)]
    while stack:
        base, sha = stack.pop()
        node = api.req("GET", "/repos/%s/git/trees/%s?recursive=1" % (repo, sha))
        for ent in node.get("tree", []):
            p = ent["path"]
            path = posixpath.join(base, p) if base else p
            if ent.get("type") == "tree":
                if node.get("truncated"):
                    stack.append((path, ent["sha"]))
                continue
            out[path] = {"mode": ent.get("mode"), "sha": ent.get("sha"),
                         "size": ent.get("size"), "type": ent.get("type")}
    return out


def post_blob(api, repo, data):
    body = {"content": base64.b64encode(data).decode("ascii"), "encoding": "base64"}
    res = api.req("POST", "/repos/%s/git/blobs" % repo, body=body, expect=(201,))
    return res["sha"]


# --------------------------------------------------------------------------
# 本地扫描
# --------------------------------------------------------------------------
class LocalTree(object):
    """本地工作树视图：路径(相对)、git mode、是否 gitlink。"""

    def __init__(self, worktree):
        self.root = os.path.abspath(worktree)
        self.subdir = ""
        self.modes = {}          # rel -> "100644"/"100755"/"120000"/"160000"
        self.index_sha = {}      # rel -> 索引里记录的 blob/commit sha
        self.tracked = set()
        self.untracked = set()
        self.diff_status = {}    # rel -> "A"/"M"/"T"（相对 base commit，若本地有该对象）
        self.skipped_gitlinks = []
        self.is_git = self._detect_git()

    def _detect_git(self):
        p = git(["rev-parse", "--show-toplevel"], self.root, allow_fail=True)
        if p.returncode != 0:
            return False
        top = p.stdout.decode("utf-8", "replace").strip().replace("\\", "/")
        root = self.root.replace("\\", "/")
        if os.path.normcase(top) != os.path.normcase(root):
            sub = os.path.relpath(self.root, top).replace("\\", "/")
            self.subdir = "" if sub == "." else sub
        return True

    def scan(self, include_untracked, include_submodules):
        if not self.is_git:
            for dirpath, dirnames, filenames in os.walk(self.root):
                dirnames[:] = [d for d in dirnames if d != ".git"]
                for fn in filenames:
                    abs_p = os.path.join(dirpath, fn)
                    rel = os.path.relpath(abs_p, self.root).replace("\\", "/")
                    execbit = os.name != "nt" and os.access(abs_p, os.X_OK)
                    self.modes[rel] = "100755" if execbit else "100644"
            self.tracked = set(self.modes)
            return
        pathspec = ["--", self.subdir] if self.subdir else []
        st = git(["ls-files", "--stage", "-z"] + pathspec, self.root)
        for rec in split_z(st.stdout):
            meta, _, path = rec.partition(b"\t")
            fields = meta.split(b" ")
            mode = fields[0].decode()
            rel = self._rel(path.decode("utf-8", "surrogateescape"))
            self.modes[rel] = mode
            if len(fields) > 1:
                self.index_sha[rel] = fields[1].decode()
            self.tracked.add(rel)
        # 未跟踪但未被 ignore 的文件：即使不参与上传，也要计入「本地存在」集合，
        # 否则会被误判成远端独有路径而触发一致性拒绝
        ot = git(["ls-files", "--others", "--exclude-standard", "-z"] + pathspec, self.root)
        for path in split_z(ot.stdout):
            rel = self._rel(path.decode("utf-8", "surrogateescape"))
            self.untracked.add(rel)
        self.skipped_gitlinks = sorted(
            p for p in self.tracked if self.modes.get(p) == "160000" and not include_submodules)

    def _rel(self, repo_path):
        if self.subdir:
            pre = self.subdir + "/"
            if repo_path.startswith(pre):
                return repo_path[len(pre):]
        return repo_path

    def abspath(self, rel):
        return os.path.join(self.root, rel.replace("/", os.sep))

    def size(self, rel):
        return os.path.getsize(self.abspath(rel))

    def diff_vs(self, base_sha):
        """worktree 相对 base commit 的 name-status（需要 base 对象在本地）。"""
        if not self.is_git:
            return False
        if git(["cat-file", "-e", base_sha + "^{commit}"], self.root,
               allow_fail=True).returncode != 0:
            return False
        pathspec = ["--", self.subdir] if self.subdir else []
        p = git(["diff", "--name-status", "-z", "--no-renames", "--no-ext-diff", base_sha]
                + pathspec, self.root)
        parts = split_z(p.stdout)
        i = 0
        while i < len(parts):
            status = parts[i].decode()
            if not status or status[0] not in "AMTDU":
                i += 1
                continue
            if i + 1 >= len(parts):
                break
            path = self._rel(parts[i + 1].decode("utf-8", "surrogateescape"))
            if status[0] != "D":
                self.diff_status[path] = status[0]
            i += 2
        return True

    def hash_paths(self, rels):
        """批量算 git blob sha（过 clean 过滤器），返回 {rel: sha}。gitlink 不参与。"""
        rels = [r for r in rels if self.modes.get(r) != "160000"]
        if not rels:
            return {}
        if not self.is_git:
            # 普通目录：直接按 git blob 格式算 sha（无 clean 过滤器）
            out = {}
            for r in rels:
                with open(self.abspath(r), "rb") as f:
                    out[r] = blob_sha_of_bytes(f.read())
            return out
        payload = b"".join(r.encode("utf-8", "surrogateescape") + b"\n" for r in rels)
        p = subprocess.run(["git", "hash-object", "--stdin-paths"], cwd=self.root,
                           input=payload, capture_output=True, timeout=600)
        if p.returncode != 0:
            raise PushError("git hash-object 失败: %s" %
                            p.stderr.decode("utf-8", "replace").strip())
        shas = p.stdout.decode().split()
        return dict(zip(rels, shas))

    def gitlink_sha(self, rel):
        """submodule gitlink 要写进 tree 的 commit sha。

        优先**索引记录值**、其次子仓 HEAD —— 顺序不能反：本工具把工作树打成一个新提交推到远端，
        本地子仓 HEAD 与远端提交 sha 天然不同（本地一堆 commit vs 远端一次 squash 提交），
        若优先 HEAD 就会写进一个远端**不存在**的 commit sha，克隆者 submodule update 直接失败。
        索引里那条值是提交者显式 stage 过的指针（= 远端可解析的 sha），它才是权威。
        """
        recorded = self.index_sha.get(rel)
        if recorded:
            return recorded
        sub = self.abspath(rel)
        p = git(["rev-parse", "HEAD"], sub, allow_fail=True)
        if p.returncode == 0 and p.stdout.strip():
            return p.stdout.decode().strip()
        return None

    def clean_bytes(self, rel, verbose=False):
        """返回 git 会存进去的字节；处理 core.autocrlf / .gitattributes。"""
        if self.modes.get(rel) == "160000":
            raise PushError("%s 是 submodule gitlink，不能当 blob 上传（用 --include-submodules "
                            "走 commit 条目）" % rel, 1)
        if self.modes.get(rel) == "120000":
            return os.readlink(self.abspath(rel)).encode("utf-8")
        with open(self.abspath(rel), "rb") as f:
            raw = f.read()
        if not self.is_git:
            return raw
        raw_sha = blob_sha_of_bytes(raw)
        p = git(["hash-object", "--path", rel.replace("\\", "/"), "--", self.abspath(rel)],
                self.root, allow_fail=True)
        if p.returncode != 0:
            return raw
        want = p.stdout.decode().strip()
        if want == raw_sha:
            return raw
        norm = raw.replace(b"\r\n", b"\n")
        if blob_sha_of_bytes(norm) == want:
            if verbose:
                log("[clean] %s: CRLF->LF 归一化后与 git clean 过滤器一致" % rel)
            return norm
        raise PushError(
            "文件 %s 需要非 CRLF 的 clean 过滤器（ident/自定义 .gitattributes），"
            "本脚本不擅自转换；请本地 git add 落地该文件或把它从推送集合排除。" % rel, 2)


# --------------------------------------------------------------------------
# 计划（plan）
# --------------------------------------------------------------------------
class Plan(object):
    def __init__(self):
        self.added = []
        self.modified = []
        self.deleted = []
        self.remote_only = []
        self.bytes_by_path = {}
        self.total_bytes = 0
        self.over_limit = []
        self.gitlinks = []
        self.used_fast_path = False
        self.remote_map = {}


def build_plan(api, args, local, base_sha, base_tree, prefix):
    remote = get_tree_recursive(api, args.repo, base_tree) if base_tree else {}
    rmap = {}
    for p, ent in remote.items():
        if prefix:
            if not p.startswith(prefix + "/"):
                continue
            rmap[p[len(prefix) + 1:]] = ent
        else:
            rmap[p] = ent

    local.scan(args.include_untracked, args.include_submodules)
    present = set(local.modes) | set(local.untracked)

    plan = Plan()
    fast = local.diff_vs(base_sha) if base_sha else False
    added, modified = set(), set()

    if fast:
        for rel, status in local.diff_status.items():
            if rel in local.skipped_gitlinks:
                continue
            if status == "A" and rel in local.untracked and not args.include_untracked:
                continue
            if status == "A":
                added.add(rel)
            else:
                modified.add(rel)
    else:
        tracked = [r for r in sorted(local.tracked) if r not in local.skipped_gitlinks]
        shas = local.hash_paths(tracked)
        for rel, sha in shas.items():
            ent = rmap.get(rel)
            if ent is None:
                added.add(rel)
            elif ent["sha"] != sha:
                modified.add(rel)

    if args.include_untracked:
        for rel in local.untracked:
            if rel in local.skipped_gitlinks:
                continue
            ent = rmap.get(rel)
            if ent is None or ent["sha"] != blob_sha_of_bytes(local.clean_bytes(rel)):
                added.add(rel)

    # 慢路径（远端提交不在本地 git 里 ⇒ 走 blob 逐路径比对）不会发现 gitlink 变化：
    # hash_paths 明确排除 160000，于是 gitlink 永远进不了 added/modified。这里补一轮显式比对，
    # 否则「子模块指针前移」会被判成空差异（2026-12-11 实测：远端 Kotera 仍停在旧 pin，
    # 工具却报「空差异：远端与本地一致」）。
    glinked_extra = set()
    if args.include_submodules:
        for rel, mode in local.modes.items():
            if mode == "160000" and rmap.get(rel, {}).get("sha") != local.gitlink_sha(rel):
                glinked_extra.add(rel)
    glinked = [r for r in (added | modified) if local.modes.get(r) == "160000"]
    glinked = sorted(set(glinked) | glinked_extra)
    added = set(r for r in added if r not in glinked)
    modified = set(r for r in modified if r not in glinked)
    plan.gitlinks = sorted(
        (r, local.gitlink_sha(r)) for r in glinked
        if rmap.get(r, {}).get("sha") != local.gitlink_sha(r))

    plan.remote_only = sorted(p for p in rmap if p not in present)
    plan.deleted = list(plan.remote_only)
    plan.added = sorted(added)
    plan.modified = sorted(modified)

    for rel in plan.added + plan.modified:
        try:
            size = local.size(rel)
        except OSError as e:
            raise PushError("无法读取 %s: %s" % (rel, e))
        plan.bytes_by_path[rel] = size
        plan.total_bytes += size
        if size > args.max_blob_bytes:
            plan.over_limit.append((rel, size))
    plan.used_fast_path = fast
    plan.remote_map = rmap
    return plan


def print_plan(args, plan, local, base_sha, base_tree, branch):
    out = sys.stdout
    out.write("[api-push] repo=%s branch=%s base=%s tree=%s remote_path=%r\n" % (
        args.repo, branch, (base_sha or "-")[:12], (base_tree or "-")[:12], args.remote_path))
    out.write("[api-push] 本地=%s git=%s 判定=%s\n" % (
        local.root, local.is_git,
        "git diff vs base（快路径）" if plan.used_fast_path else
        ("blob-sha 逐路径比对（慢路径）" if local.is_git else "普通目录：全部按新增")))
    if getattr(local, "skipped_gitlinks", None):
        out.write("[api-push] 跳过 submodule gitlink（--include-submodules 才纳入）: %s\n"
                  % ", ".join(local.skipped_gitlinks))
    total = len(plan.added) + len(plan.modified) + len(plan.deleted)
    out.write("[api-push] 变更 %d 项：新增 %d / 修改 %d / 删除 %d，待上传 %s\n" % (
        total, len(plan.added), len(plan.modified), len(plan.deleted), human(plan.total_bytes)))
    for flag, paths in (("A", plan.added), ("M", plan.modified), ("D", plan.deleted)):
        for rel in paths:
            size = plan.bytes_by_path.get(rel)
            out.write("  %s  %10s  %s\n" % (
                flag, human(size) if size is not None else "-", rel))
    for rel, sha in getattr(plan, "gitlinks", []):
        out.write("  S  %10s  %s -> commit %s\n" % ("gitlink", rel, (sha or "-")[:12]))
    if plan.total_bytes:
        out.write("[api-push] 上传字节合计 %d B（%s），最大单文件 %s\n" % (
            plan.total_bytes, human(plan.total_bytes),
            human(max(plan.bytes_by_path.values())) if plan.bytes_by_path else "-"))
    if plan.remote_only:
        out.write("[api-push] 远端独有路径 %d 条（本地没有）:\n" % len(plan.remote_only))
        for rel in plan.remote_only:
            out.write("  !  %s\n" % rel)
    out.flush()


# --------------------------------------------------------------------------
# 执行
# --------------------------------------------------------------------------
def default_message(plan, local, branch):
    stamp = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    head = "[api-push] %s: %d 文件（+%d ~%d -%d），via Git Data API" % (
        branch, len(plan.added) + len(plan.modified) + len(plan.deleted),
        len(plan.added), len(plan.modified), len(plan.deleted))
    body = ["", "worktree: %s" % local.root, "at: %s" % stamp, "", "A:"]
    body += ["  " + p for p in plan.added] or ["  (none)"]
    body += ["M:"] + (["  " + p for p in plan.modified] or ["  (none)"])
    body += ["D:"] + (["  " + p for p in plan.deleted] or ["  (none)"])
    return head + "\n" + "\n".join(body)


def do_push(api, args, local, plan, base_sha, branch, prefix, dry_run,
            target_exists=True):
    if (not plan.added and not plan.modified and not plan.deleted
            and not getattr(plan, "gitlinks", [])):
        print("[api-push] 空差异：远端与本地一致，未创建任何提交（幂等）。")
        return {"changed": False, "branch": branch, "base": base_sha}

    def rpath(r):
        return prefix + "/" + r if prefix else r

    entries = []
    uploaded = []
    for rel in plan.added + plan.modified:
        data = local.clean_bytes(rel, verbose=args.verbose)
        sha = blob_sha_of_bytes(data)
        mode = local.modes.get(rel, "100644")
        if dry_run:
            uploaded.append({"path": rpath(rel), "bytes": len(data), "sha": sha,
                             "uploaded": False})
            entries.append({"path": rpath(rel), "mode": mode, "type": "blob", "sha": sha})
            continue
        t0 = time.time()
        new_sha = post_blob(api, args.repo, data)
        dt = time.time() - t0
        if new_sha != sha:
            log("[api-push] 警告：%s 远端 blob %s != 本地计算 %s（内容存在过滤器差异）"
                % (rel, new_sha, sha))
        uploaded.append({"path": rpath(rel), "bytes": len(data), "sha": new_sha,
                         "uploaded": True, "seconds": round(dt, 2)})
        entries.append({"path": rpath(rel), "mode": mode, "type": "blob", "sha": new_sha})
        if args.verbose:
            log("[api-push] blob %s %s %s (%.2fs)" % (
                new_sha[:10], rel, human(len(data)), dt))

    for rel, sha in getattr(plan, "gitlinks", []):
        entries.append({"path": rpath(rel), "mode": "160000", "type": "commit", "sha": sha})

    for rel in plan.deleted:
        entries.append({"path": rpath(rel), "mode": "100644", "type": "blob", "sha": None})

    if dry_run:
        tree_sha = "(dry-run)"
    else:
        tree_body = {"tree": entries}
        if base_sha:
            tree_body["base_tree"] = get_commit(api, args.repo, base_sha)["tree"]["sha"]
        tree_sha = api.req("POST", "/repos/%s/git/trees" % args.repo, body=tree_body,
                           expect=(201,))["sha"]

    message = args.message if args.message else default_message(plan, local, branch)
    commit_sha = None
    if not dry_run:
        commit_body = {"message": message, "tree": tree_sha}
        if base_sha:
            commit_body["parents"] = [base_sha]
        commit_sha = api.req("POST", "/repos/%s/git/commits" % args.repo,
                             body=commit_body, expect=(201,))["sha"]

    ref_kind = "none"
    if not dry_run:
        if target_exists:
            try:
                api.req("PATCH", "/repos/%s/git/refs/heads/%s" % (args.repo, branch),
                        body={"sha": commit_sha, "force": False})
                ref_kind = "patched"
            except PushError as e:
                if "HTTP 422" in str(e):
                    raise PushError(
                        "refs/heads/%s 拒绝快进（推送期间远端又被推进）。重跑即可，"
                        "脚本会重新取远端头。原始响应: %s" % (branch, str(e)[:400]), 1)
                raise
        else:
            api.req("POST", "/repos/%s/git/refs" % args.repo,
                    body={"ref": "refs/heads/" + branch, "sha": commit_sha}, expect=(201,))
            ref_kind = "created"

    return {
        "changed": True,
        "repo": args.repo,
        "branch": branch,
        "base": base_sha,
        "commit": commit_sha,
        "tree": tree_sha,
        "ref": ref_kind,
        "message": message,
        "counts": {"added": len(plan.added), "modified": len(plan.modified),
                   "deleted": len(plan.deleted)},
        "bytes": plan.total_bytes,
        "files": uploaded,
        "deleted_paths": [rpath(r) for r in plan.deleted],
        "dry_run": dry_run,
    }


# --------------------------------------------------------------------------
# main
# --------------------------------------------------------------------------
def resolve_token(arg):
    if arg:
        return arg
    tok = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if tok:
        return tok.strip()
    try:
        p = subprocess.run(["gh", "auth", "token"], capture_output=True, timeout=30)
        if p.returncode == 0 and p.stdout.strip():
            return p.stdout.decode().strip()
    except (OSError, subprocess.SubprocessError):
        pass
    raise PushError("没有 token：设 GITHUB_TOKEN、或用 --token、或先 gh auth login。", 3)


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="用 GitHub Git Data API 推送本地工作树差异（替代 git push）")
    ap.add_argument("--repo", required=True, help="owner/name")
    ap.add_argument("--worktree", required=True)
    ap.add_argument("--branch", default="main")
    ap.add_argument("--base", default="main")
    ap.add_argument("--remote-path", default="")
    ap.add_argument("--message", default=None)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--include-untracked", action="store_true")
    ap.add_argument("--include-submodules", action="store_true")
    ap.add_argument("--max-blob-bytes", type=int, default=DEFAULT_MAX_BLOB)
    ap.add_argument("--token", default=None)
    ap.add_argument("--proxy", default=None)
    ap.add_argument("--api-base", default="https://api.github.com")
    ap.add_argument("--json-out", default=None)
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args(argv)

    args.remote_path = args.remote_path.strip("/").replace("\\", "/")
    if not os.path.isdir(args.worktree):
        raise PushError("worktree 不存在: %s" % args.worktree)

    token = resolve_token(args.token)
    proxy = (args.proxy or os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
             or os.environ.get("HTTP_PROXY") or os.environ.get("ALL_PROXY"))
    api = Api(token, api_base=args.api_base, proxy=proxy, verbose=args.verbose)

    branch = args.branch
    base_sha = get_branch_sha(api, args.repo, branch)
    target_exists = base_sha is not None
    if base_sha is None:
        base_sha = get_branch_sha(api, args.repo, args.base)
        if base_sha is None:
            raise PushError("分支 %s / %s 都不存在；--base 需指向一个已存在的分支"
                            % (branch, args.base), 1)
        log("[api-push] 分支 %s 不存在，将从 %s(%s) 派生"
            % (branch, args.base, base_sha[:12]))
    base_tree = get_commit(api, args.repo, base_sha)["tree"]["sha"]

    local = LocalTree(args.worktree)
    plan = build_plan(api, args, local, base_sha, base_tree, args.remote_path)

    if plan.over_limit:
        msg = ["拒绝：以下文件超过单文件上限 %s：" % human(args.max_blob_bytes)]
        msg += ["  %s  %s (%d B)" % (rel, human(size), size) for rel, size in plan.over_limit]
        msg.append("请缩小文件或用 Release/LFS 分发；本脚本不做静默跳过。")
        raise PushError("\n".join(msg), 2)

    if plan.remote_only and not args.force:
        msg = ["拒绝：远端分支 %s 有 %d 个本地没有的路径（别人推的增量或本地删除）。"
               % (branch, len(plan.remote_only)),
               "为避免抹掉别人的提交，默认中止。确认要删再重跑并加 --force："]
        msg += ["  " + p for p in plan.remote_only]
        raise PushError("\n".join(msg), 2)
    if plan.remote_only and args.force:
        log("[api-push] --force：将删除远端独有路径 %d 条: %s"
            % (len(plan.remote_only), ", ".join(plan.remote_only)))

    print_plan(args, plan, local, base_sha, base_tree, branch)
    result = do_push(api, args, local, plan, base_sha, branch, args.remote_path,
                     args.dry_run, target_exists)

    if result.get("changed"):
        if args.dry_run:
            print("[api-push] dry-run：以上是待上传路径与字节数，未写远端。")
        else:
            print("[api-push] OK commit=%s tree=%s ref=%s"
                  % (result["commit"], result["tree"], result["ref"]))
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        print("[api-push] 结果已写入 %s" % args.json_out)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except PushError as e:
        log("[api-push] ERROR(%d) %s" % (getattr(e, "code", 1), e))
        sys.exit(getattr(e, "code", 1))
    except KeyboardInterrupt:
        sys.exit(130)
