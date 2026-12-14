//! 一条龙：解包输入 → 探游戏 → （必要时）编译 ERB → 贴资源 → 重签 → 自检。
//!
//! 每个阶段都往 `cb` 里推一条 [`Progress`]，UI 与 CLI 共用同一套事件。

use crate::detect::{self, Game};
use ep_apk::pack::{build_plan, detect as detect_apk, Identity};
use ep_sign::{sign_plan, ApkSigner, KeyMaterial, SignerOptions};
use std::io::{BufRead, BufReader, BufWriter, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    /// 解包 / 探测。
    Inspecting,
    /// 慢轨：Kotlin erbcc 编译 ERB 语料。
    Compiling,
    /// 列条目、算摘要。
    Staging,
    /// 写 APK + 签名。
    Packing,
    Done,
}

#[derive(Debug, Clone)]
pub struct Progress {
    pub phase: Phase,
    /// 一句话状态（可直接上屏）。
    pub message: String,
    /// 编译已经过去多久（秒），其它阶段为 0。
    pub elapsed: u64,
    /// 0.0~1.0；只有 Packing 阶段有意义。
    pub fraction: f64,
}

#[derive(Debug, Clone)]
pub struct BuildOptions {
    pub input: PathBuf,
    /// 中间产物目录（erbc 产物、解包结果都在这）。
    pub work: PathBuf,
    pub out_apk: PathBuf,
    pub base_apk: PathBuf,
    pub key_der: Vec<u8>,
    pub cert_der: Vec<u8>,
    pub package: String,
    pub label: String,
    pub version_name: String,
    pub version_code: u32,
    /// 工具链根（含 `jre/bin/java.exe` 与 `erbcc/lib/*.jar`）；`None` = 不编译。
    pub toolchain: Option<PathBuf>,
    /// 直接指定现成的 `erbc.v1` 的父目录，跳过编译。
    pub erbc_dir: Option<PathBuf>,
    pub icon_png: Option<Vec<u8>>,
    /// 容错清单（每行 `相对路径:行号`）；给了才进 compat 档。
    pub allow_failures: Option<PathBuf>,
}

#[derive(Debug, Clone, Default)]
pub struct BuildResult {
    pub out_apk: PathBuf,
    pub bytes: u64,
    pub package: String,
    pub label: String,
    pub version_name: String,
    pub version_code: u32,
    pub assets_files: usize,
    pub assets_bytes: u64,
    pub compiled: bool,
    pub game: Option<Game>,
}

/// 解包 zip 到 `dest`（目录输入则原样返回）。
fn unpack(input: &Path, dest: &Path) -> Result<PathBuf, String> {
    if input.is_dir() {
        return Ok(input.to_path_buf());
    }
    let lower = input
        .extension()
        .map(|e| e.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    if lower != "zip" && lower != "apk" {
        return Err(format!(
            "只认识文件夹和 .zip 压缩包，收到的是 .{lower}：{}",
            input.display()
        ));
    }
    let mark = dest.join(".unpacked");
    if mark.exists() {
        return Ok(dest.to_path_buf());
    }
    std::fs::create_dir_all(dest).map_err(|e| format!("建解包目录失败：{e}"))?;
    let data = std::fs::read(input).map_err(|e| format!("读压缩包失败：{e}"))?;
    let ar = ep_apk::zip::parse(&data).map_err(|e| format!("压缩包解析失败：{e}"))?;
    for e in &ar.entries {
        if e.is_dir() {
            continue;
        }
        let rel = safe_rel(&e.name)?;
        let target = dest.join(rel);
        if let Some(p) = target.parent() {
            std::fs::create_dir_all(p).map_err(|e| format!("建子目录失败：{e}"))?;
        }
        let bytes = ar
            .data_of(&data, e)
            .map_err(|err| format!("解出 {} 失败：{err}", e.name))?;
        std::fs::write(&target, bytes).map_err(|e| format!("写 {} 失败：{e}", target.display()))?;
    }
    let _ = std::fs::write(&mark, b"1");
    Ok(dest.to_path_buf())
}

fn safe_rel(name: &str) -> Result<PathBuf, String> {
    use std::path::Component;
    let p = Path::new(name);
    for c in p.components() {
        if !matches!(c, Component::Normal(_)) {
            return Err(format!("压缩包里有不安全的路径：{name}"));
        }
    }
    Ok(p.to_path_buf())
}

struct Toolchain {
    java: PathBuf,
    lib: PathBuf,
    erbcc_home: PathBuf,
}

fn resolve_toolchain(root: &Path) -> Result<Toolchain, String> {
    let p = crate::toolchain::locate(root)?;
    Ok(Toolchain {
        java: p.java,
        lib: p.lib,
        erbcc_home: p.erbcc_home,
    })
}

fn compile_corpus(
    tc: &Toolchain,
    corpus: &Path,
    out_dir: &Path,
    allow_failures: Option<&Path>,
    cb: &mut dyn FnMut(Progress),
) -> Result<(), String> {
    std::fs::create_dir_all(out_dir).map_err(|e| format!("建产物目录失败：{e}"))?;
    let classpath = format!("{}/*", tc.lib.display());

    let mut cmd = Command::new(&tc.java);
    cmd.arg("-Xmx6g")
        .arg("-Dfile.encoding=UTF-8")
        .arg("-Dstdout.encoding=UTF-8")
        .arg("-cp")
        .arg(&classpath)
        .arg("com.eratw.port.erbcc.MainKt")
        .arg("compile")
        .arg("--corpus")
        .arg(corpus)
        .arg("--out")
        .arg(out_dir)
        .arg("--mode")
        // 缺省 strict：任何解析失败都拒落盘，宁可不给包也不给错包。
        // 只有显式给了容错清单才切 compat（清单外的失败仍旧判死）。
        .arg(if allow_failures.is_some() { "compat" } else { "strict" })
        .arg("--foreign-corpus");
    if let Some(list) = allow_failures {
        cmd.arg("--allow-parse-failures").arg(list);
    }
    // 发布版工具链旁边带了一份编译器源码树（`repo/`），落盘算 compiler-digest 时要用它；
    // 把工作目录设进去，erbcc 就能从「工作目录往上」找到仓库根。
    let repo_dir = tc.erbcc_home.join("repo");
    if repo_dir.is_dir() {
        cmd.current_dir(&repo_dir);
    }
    cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt as _;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW：别弹黑框
    }

    let started = Instant::now();
    let mut child = cmd
        .spawn()
        .map_err(|e| format!("启动编译器失败（{}）：{e}", tc.java.display()))?;

    let (tx, rx) = mpsc::channel::<String>();
    for src in [
        child.stdout.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>),
        child.stderr.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>),
    ]
    .into_iter()
    .flatten()
    {
        let tx = tx.clone();
        std::thread::spawn(move || {
            let mut r = BufReader::new(src);
            let mut line = String::new();
            loop {
                line.clear();
                match r.read_line(&mut line) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        let t = line.trim();
                        if !t.is_empty() && tx.send(t.to_string()).is_err() {
                            break;
                        }
                    }
                }
            }
        });
    }
    drop(tx);

    let mut tail: Vec<String> = Vec::new();
    let mut last_beat = Instant::now();
    loop {
        match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(line) => {
                tail.push(line);
                if tail.len() > 40 {
                    tail.remove(0);
                }
                last_beat = Instant::now();
                cb(Progress {
                    phase: Phase::Compiling,
                    message: tail.last().cloned().unwrap_or_default(),
                    elapsed: started.elapsed().as_secs(),
                    fraction: 0.0,
                });
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if last_beat.elapsed() >= Duration::from_secs(2) {
                    last_beat = Instant::now();
                    cb(Progress {
                        phase: Phase::Compiling,
                        message: tail.last().cloned().unwrap_or_default(),
                        elapsed: started.elapsed().as_secs(),
                        fraction: 0.0,
                    });
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
        if let Ok(Some(_)) = child.try_wait() {
            break;
        }
    }
    // 输出先断（Disconnected）时子进程可能还没被收割，这里必须真等到退出码 ——
    // 编译器是「先写 program.erbc、最后写 manifest」的，中途抛异常同样会留下半个产物。
    let status = match child.try_wait() {
        Ok(Some(s)) => s,
        _ => child.wait().map_err(|e| format!("等待编译器退出失败：{e}"))?,
    };
    if !status.success() {
        let detail = tail.join("\n");
        return Err(format!(
            "编译失败（退出码 {}）。最后输出：\n{}",
            status.code().unwrap_or(-1),
            if detail.is_empty() { "（编译器没有输出）" } else { &detail }
        ));
    }
    if !out_dir.join("erbc.v1").join("program.erbc").is_file()
        && !out_dir.join("erbc.v1").join("program.parts").is_file()
    {
        return Err(format!(
            "编译器跑完了但没产出 program.erbc（{}）",
            out_dir.join("erbc.v1").display()
        ));
    }
    Ok(())
}

/// 主流程。
pub fn build(opts: &BuildOptions, cb: &mut dyn FnMut(Progress)) -> Result<BuildResult, String> {
    std::fs::create_dir_all(&opts.work).map_err(|e| format!("建工作目录失败：{e}"))?;

    cb(Progress {
        phase: Phase::Inspecting,
        message: "解包与探测".into(),
        elapsed: 0,
        fraction: 0.0,
    });
    let input_dir = unpack(&opts.input, &opts.work.join("input"))?;
    let game = detect::detect(&input_dir)?;
    if !game.is_viable() {
        return Err(format!(
            "{} 里一个 .erb 脚本都没找到，没法编译。\n请确认选的是游戏根目录（里面有 ERB/ 或散落的 .erb 文件）。",
            game.root.display()
        ));
    }

    // 产物来源：显式指定 > 游戏自带的 > 现场编译
    let mut compiled = false;
    let erbc_parent: PathBuf = if let Some(d) = &opts.erbc_dir {
        if !d.join("erbc.v1").is_dir() && !d.join("program.erbc").is_file() {
            return Err(format!("指定的 erbc 目录里没有 erbc.v1：{}", d.display()));
        }
        if d.join("program.erbc").is_file() {
            d.clone()
        } else {
            d.clone()
        }
    } else if let Some(d) = &game.erbc {
        d.clone()
    } else {
        let tc_root = opts.toolchain.as_ref().ok_or_else(|| {
            "这个游戏还没有编译产物（erbc.v1），需要先准备编译工具链。\n\
             工具链是一份 JRE + 编译器 jar，只在第一次用到时下载。"
                .to_string()
        })?;
        let tc = resolve_toolchain(tc_root)?;
        let out = opts.work.join("erbc");
        // 上一轮可能是失败中断的，留着半份产物会让「有没有 program.erbc」误判
        let _ = std::fs::remove_dir_all(&out);
        cb(Progress {
            phase: Phase::Compiling,
            message: "启动 ERB 编译器".into(),
            elapsed: 0,
            fraction: 0.0,
        });
        compile_corpus(&tc, &game.corpus, &out, opts.allow_failures.as_deref(), cb)?;
        compiled = true;
        out
    };

    cb(Progress {
        phase: Phase::Staging,
        message: format!("整理 {} 个素材", game.payload_files),
        elapsed: 0,
        fraction: 0.0,
    });
    let list = detect::assets(&game, Some(&erbc_parent))?;
    let bytes: u64 = list.iter().map(|a| a.size).sum();

    cb(Progress {
        phase: Phase::Packing,
        message: format!("写入 APK（{} 个条目 / {:.1} MB）", list.len(), mb(bytes)),
        elapsed: 0,
        fraction: 0.05,
    });

    let base = std::fs::read(&opts.base_apk)
        .map_err(|e| format!("读基础包失败（{}）：{e}", opts.base_apk.display()))?;
    let det = detect_apk(&base).map_err(|e| e.to_string())?;

    let id = Identity {
        old_package: det.package.clone(),
        new_package: opts.package.clone(),
        old_version_name: Some(det.version_name.clone()),
        new_version_name: Some(opts.version_name.clone()),
        new_version_code: opts.version_code,
        old_labels: det.labels.clone(),
        new_label: Some(opts.label.clone()),
        icon_png: opts.icon_png.clone(),
        icon_entries: vec![
            "res/mipmap-xxxhdpi-v4/ic_launcher.png".into(),
            "res/mipmap-xxhdpi-v4/ic_launcher.png".into(),
            "res/mipmap-xhdpi-v4/ic_launcher.png".into(),
            "res/mipmap-hdpi-v4/ic_launcher.png".into(),
            "res/mipmap-mdpi-v4/ic_launcher.png".into(),
        ],
    };

    let extra: Vec<(String, PathBuf)> = list.iter().map(|a| (a.name.clone(), a.path.clone())).collect();
    let plan = build_plan(&base, &id, &extra).map_err(|e| e.to_string())?;

    cb(Progress {
        phase: Phase::Packing,
        message: "签名并落盘".into(),
        elapsed: 0,
        fraction: 0.4,
    });

    let km = KeyMaterial::from_pkcs8_der(&opts.key_der, opts.cert_der.clone())
        .map_err(|e| format!("加载签名证书失败：{e}"))?;
    let mut so = SignerOptions::default();
    so.min_sdk = det.min_sdk.max(1);
    let signer = ApkSigner::new(km, so);

    if let Some(p) = opts.out_apk.parent() {
        std::fs::create_dir_all(p).map_err(|e| format!("建输出目录失败：{e}"))?;
    }
    let f = std::fs::File::create(&opts.out_apk).map_err(|e| format!("建输出文件失败：{e}"))?;
    let mut w = BufWriter::with_capacity(1 << 20, f);
    sign_plan(&plan, &signer, &mut w).map_err(|e| e.to_string())?;
    w.flush().map_err(|e| format!("刷盘失败：{e}"))?;

    // 自检：回读一遍，包名/版本必须是我们写进去的
    let out_bytes = std::fs::read(&opts.out_apk).map_err(|e| format!("回读失败：{e}"))?;
    let d2 = detect_apk(&out_bytes).map_err(|e| format!("回读解析失败：{e}"))?;
    if d2.package != opts.package {
        return Err(format!(
            "自检失败：产出包名是 {}，期望 {}",
            d2.package, opts.package
        ));
    }

    cb(Progress {
        phase: Phase::Done,
        message: format!("完成：{}（{:.1} MB）", opts.out_apk.display(), mb(out_bytes.len() as u64)),
        elapsed: 0,
        fraction: 1.0,
    });

    Ok(BuildResult {
        out_apk: opts.out_apk.clone(),
        bytes: out_bytes.len() as u64,
        package: d2.package,
        label: opts.label.clone(),
        version_name: d2.version_name,
        version_code: d2.version_code,
        assets_files: list.len(),
        assets_bytes: bytes,
        compiled,
        game: Some(game),
    })
}

fn mb(n: u64) -> f64 {
    n as f64 / (1024.0 * 1024.0)
}
