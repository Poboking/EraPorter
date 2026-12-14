// EraPorter Studio 前端：纯静态，不打包、不依赖 npm。
// 与后端只通过两个口子说话：invoke 下命令，listen 收进度事件。

const core = window.__TAURI__ && window.__TAURI__.core;
const events = window.__TAURI__ && window.__TAURI__.event;

const $ = (id) => document.getElementById(id);
const el = {
  drop: $("drop"),
  game: $("game"),
  notes: $("notes"),
  noteList: $("note-list"),
  status: $("status"),
  log: $("log"),
  prog: $("prog"),
  progMsg: $("prog-msg"),
  progPct: $("prog-pct"),
  progFill: $("prog-fill"),
  btnGo: $("btn-go"),
  inLabel: $("in-label"),
  inPackage: $("in-package"),
  inVName: $("in-vname"),
  inVCode: $("in-vcode"),
  inOut: $("in-out"),
  tcDot: $("tc-dot"),
  tcText: $("tc-text"),
  tcHint: $("tc-hint"),
  tcBar: $("tc-bar"),
  tcBarFill: $("tc-bar i"),
  btnTcDl: $("btn-tc-dl"),
  btnTcLocal: $("btn-tc-local"),
};

let state = { input: null, game: null, running: false, toolchainReady: false };
let unlisten = [];

function fmtBytes(n) {
  if (!n) return "0 B";
  const u = ["B", "KB", "MB", "GB"];
  let i = 0;
  let v = n;
  while (v >= 1024 && i < u.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${u[i]}`;
}

function logLine(text, cls) {
  const t = new Date().toLocaleTimeString("zh-CN", { hour12: false });
  const line = document.createElement("div");
  line.innerHTML = `<b>${t}</b> <span class="${cls || ""}"></span>`;
  line.querySelector("span").textContent = text;
  el.log.appendChild(line);
  el.log.scrollTop = el.log.scrollHeight;
}

function setStatus(text, cls) {
  el.status.textContent = text;
  el.status.className = "status " + (cls || "");
}

function setBusy(busy) {
  state.running = busy;
  el.btnGo.disabled = busy || !state.input;
  el.btnGo.textContent = busy ? "打包中…" : "开始打包";
  el.drop.classList.toggle("hidden", busy && !!state.game);
}

function slugify(s) {
  return (
    s
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, "-")
      .replace(/^-+|-+$/g, "")
      .slice(0, 24) || "era-game"
  );
}

function renderGame(dto) {
  state.game = dto;
  el.game.classList.remove("hidden");
  $("f-root").textContent = dto.root;
  $("f-title").textContent = dto.title;
  $("f-erb").textContent = `${dto.erb_files} 个文件 / ${fmtBytes(dto.erb_bytes)}`;
  $("f-payload").textContent = `${dto.payload_files} 个文件 / ${fmtBytes(dto.payload_bytes)}`;
  $("f-dirs").innerHTML = dto.dirs.map((d) => `<span class="chip">${d}</span>`).join("");

  const notes = [...dto.warnings];
  if (!dto.has_erbc) {
    notes.push("没有现成编译产物：打包时会先把 ERB 脚本编译一遍，大语料要等几十分钟。");
  }
  if (notes.length) {
    el.notes.classList.remove("hidden");
    el.noteList.innerHTML = "";
    notes.forEach((n) => {
      const li = document.createElement("li");
      li.textContent = n;
      el.noteList.appendChild(li);
    });
  } else {
    el.notes.classList.add("hidden");
  }
}

function renderToolchain(tc) {
  state.toolchainReady = tc.installed;
  if (tc.installed) {
    el.tcDot.className = "led ok";
    el.tcText.textContent = "编译器就绪";
    el.tcHint.textContent = tc.root;
    el.btnTcDl.classList.add("hidden");
  } else {
    el.tcDot.className = "led need";
    el.tcText.textContent = "缺少编译器";
    el.tcHint.textContent = tc.manifest
      ? "这个游戏还没有编译产物，打包前要先下载编译器（一份精简 JRE + 编译器 jar）。"
      : "没有找到工具链清单 toolchain.json，只能指定一份本地工具链目录。";
    el.btnTcDl.classList.toggle("hidden", !tc.manifest);
  }
}

async function inspect(path) {
  if (!path) return;
  state.input = path;
  setStatus("识别中", "busy");
  logLine(`正在识别 ${path}`);
  try {
    const r = await core.invoke("inspect", { path });
    renderToolchain(r.toolchain);
    if (!r.ok) {
      setStatus("识别失败", "err");
      logLine(r.error || "识别失败", "bad");
      el.game.classList.add("hidden");
      el.notes.classList.add("hidden");
      el.btnGo.disabled = true;
      return;
    }
    renderGame(r.game);
    el.inLabel.value = r.defaults.label;
    el.inPackage.value = r.defaults.package;
    el.inVName.value = r.defaults.version_name;
    el.inVCode.value = r.defaults.version_code;
    el.inOut.value = r.defaults.out_dir;
    setStatus("已识别", "done");
    logLine(
      `识别完成：${r.game.title}（${r.game.erb_files} 个脚本，素材 ${fmtBytes(r.game.payload_bytes)}）`,
      "ok"
    );
    el.btnGo.disabled = false;
  } catch (e) {
    setStatus("识别失败", "err");
    logLine(String(e), "bad");
  }
}

async function startBuild() {
  if (!state.input || state.running) return;
  if (!state.toolchainReady && state.game && !state.game.has_erbc) {
    logLine("还没有编译器，先去右边准备工具链", "warn");
    setStatus("缺编译器", "err");
    return;
  }
  const req = {
    input: state.input,
    outDir: el.inOut.value.trim(),
    package: el.inPackage.value.trim(),
    label: el.inLabel.value.trim() || "era game",
    versionName: el.inVName.value.trim() || "1.0.0",
    versionCode: parseInt(el.inVCode.value, 10) || 1,
  };
  if (!/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/.test(req.package)) {
    logLine("包名不合法：要像 com.eraporter.mygame 这样", "bad");
    setStatus("包名不合法", "err");
    return;
  }
  setBusy(true);
  setStatus("打包中", "busy");
  el.prog.classList.remove("hidden");
  el.progFill.style.width = "2%";
  el.progMsg.textContent = "准备中";
  el.progPct.textContent = "0%";
  logLine(`开始打包 → ${req.outDir}`);
  try {
    await core.invoke("start_build", { req });
  } catch (e) {
    setBusy(false);
    setStatus("失败", "err");
    logLine(String(e), "bad");
  }
}

function onProgress(p) {
  const pct = Math.round((p.fraction || 0) * 100);
  el.prog.classList.remove("hidden");
  el.progMsg.textContent = p.message || p.phase;
  el.progPct.textContent = `${pct}%`;
  el.progFill.style.width = `${pct}%`;
  if (p.phase === "compile" && p.elapsed) {
    el.progMsg.textContent = `编译中 ${p.elapsed}s · ${p.message}`;
  }
}

async function bindBackend() {
  if (!events) {
    logLine("后端事件通道不可用：请通过 exe 启动，而不是直接开网页", "bad");
    return;
  }
  unlisten.push(
    await events.listen("build-progress", (e) => onProgress(e.payload)),
    await events.listen("build-done", (e) => {
      const r = e.payload;
      setBusy(false);
      el.progFill.style.width = "100%";
      el.progPct.textContent = "100%";
      el.progMsg.textContent = "完成";
      setStatus("完成", "done");
      logLine(
        `打包完成：${r.outApk}（${fmtBytes(r.bytes)}，${r.assetsFiles} 个素材${r.compiled ? "，已编译脚本" : ""}）`,
        "ok"
      );
      core.invoke("reveal", { path: r.outApk }).catch(() => {});
    }),
    await events.listen("build-error", (e) => {
      setBusy(false);
      setStatus("失败", "err");
      el.progFill.style.width = "0%";
      el.progMsg.textContent = "失败";
      String(e.payload)
        .split("\n")
        .forEach((l) => logLine(l, "bad"));
    }),
    await events.listen("toolchain-progress", (e) => {
      const p = e.payload;
      el.tcBar.classList.remove("hidden");
      el.tcBarFill.style.width = `${Math.round((p.fraction || 0) * 100)}%`;
      el.tcText.textContent = `${p.phase} ${p.message}`.trim();
    }),
    await events.listen("toolchain-done", (e) => {
      el.tcBar.classList.add("hidden");
      renderToolchain(e.payload);
      logLine("编译器就绪", "ok");
      setStatus("待命", "");
    }),
    await events.listen("toolchain-error", (e) => {
      el.tcBar.classList.add("hidden");
      setStatus("下载失败", "err");
      logLine(String(e.payload), "bad");
    })
  );

  // 拖拽：Tauri 会把系统级拖放变成事件，不触发 HTML5 拖放
  try {
    await events.listen("tauri://drag-enter", () => el.drop.classList.add("hot"));
    await events.listen("tauri://drag-leave", () => el.drop.classList.remove("hot"));
    await events.listen("tauri://drag-drop", (e) => {
      el.drop.classList.remove("hot");
      const paths = (e.payload && e.payload.paths) || [];
      if (paths.length) inspect(paths[0]);
    });
  } catch (err) {
    logLine(`拖放未启用：${err}`, "warn");
  }
}

function wire() {
  $("btn-folder").onclick = async () => {
    const p = await core.invoke("pick_folder");
    if (p) inspect(p);
  };
  $("btn-archive").onclick = async () => {
    const p = await core.invoke("pick_archive");
    if (p) inspect(p);
  };
  $("btn-clear").onclick = () => {
    state.input = null;
    state.game = null;
    el.game.classList.add("hidden");
    el.notes.classList.add("hidden");
    el.btnGo.disabled = true;
    setStatus("待命", "");
  };
  $("btn-out").onclick = async () => {
    const p = await core.invoke("pick_out_dir");
    if (p) el.inOut.value = p;
  };
  el.btnGo.onclick = startBuild;

  el.btnTcDl.onclick = async () => {
    el.btnTcDl.disabled = true;
    setStatus("下载编译器", "busy");
    try {
      await core.invoke("install_toolchain");
    } catch (e) {
      logLine(String(e), "bad");
      setStatus("下载失败", "err");
    } finally {
      el.btnTcDl.disabled = false;
    }
  };

  el.btnTcLocal.onclick = async () => {
    const dir = await core.invoke("pick_toolchain_dir");
    if (!dir) return;
    try {
      const tc = await core.invoke("use_local_toolchain", { dir });
      renderToolchain(tc);
      logLine(`已改用本地工具链：${dir}`, "ok");
    } catch (e) {
      logLine(String(e), "bad");
    }
  };

  el.inLabel.oninput = () => {
    const v = el.inLabel.value.trim();
    if (v) el.inPackage.value = `com.eraporter.${slugify(v)}`;
  };
}

async function boot() {
  wire();
  await bindBackend();
  logLine("EraPorter Studio 已就绪，把游戏拖进来即可");
  try {
    const tc = await core.invoke("toolchain_status");
    if (tc) renderToolchain(tc);
  } catch (e) {
    logLine(`读工具链状态失败：${e}`, "warn");
  }
}

boot();
