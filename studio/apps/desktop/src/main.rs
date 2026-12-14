//! EraPorter Studio —— 把本地 era 游戏一键打成 APK 的桌面壳。
//!
//! 壳层只做四件事：选文件、跑流程、把进度推给前端、把结果摊开给用户看。
//! 真正的字节活全在 `ep-game` / `ep-apk` / `ep-sign` 里。

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use ep_game::{BuildOptions, Phase};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use tauri::{AppHandle, Emitter, Manager};

/// 骨架 APK 与签名材料编进 exe：用户拿到的就是一个自包含的 exe，不依赖旁边有什么文件。
const BASE_APK: &[u8] = include_bytes!("../../../resources/base/base.apk");
const KEY_DER: &[u8] = include_bytes!("../../../resources/keys/eraporter.key.der");
const CERT_DER: &[u8] = include_bytes!("../../../resources/keys/eraporter.crt.der");
/// 慢轨编译器也一起内置：一份精简 JRE + erbcc（含编译器源码树）。
/// 代价是 exe 大 31 MB，换来「第一次点打包就能用」，一个字节都不用联网。
const TC_JRE: &[u8] = include_bytes!("../../../resources/toolchain/jre.zip");
const TC_ERBCC: &[u8] = include_bytes!("../../../resources/toolchain/erbcc.zip");

fn appdata() -> PathBuf {
    std::env::var("LOCALAPPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(|_| std::env::temp_dir())
        .join("EraPorter")
}

fn toolchain_root() -> PathBuf {
    if let Ok(p) = std::env::var("ERAPORTER_TOOLCHAIN_DIR") {
        return PathBuf::from(p);
    }
    let root = appdata().join("toolchain");
    // 用户手动指定过本地工具链：指针优先，且目录还在才认
    if let Ok(s) = std::fs::read_to_string(root.join("local.txt")) {
        let p = PathBuf::from(s.trim());
        if toolchain_ready(&p) {
            return p;
        }
    }
    root
}

fn out_root() -> PathBuf {
    let docs = std::env::var("USERPROFILE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| std::env::temp_dir())
        .join("Documents");
    docs.join("EraPorter")
}

/// 工具链就位的判据：JRE 在、编译器的 lib 在。
fn toolchain_ready(root: &Path) -> bool {
    ep_game::toolchain::is_ready(root)
}

#[derive(Serialize, Clone)]
struct GameDto {
    root: String,
    title: String,
    corpus: String,
    erb_files: usize,
    erb_bytes: u64,
    dirs: Vec<String>,
    payload_bytes: u64,
    payload_files: usize,
    has_erbc: bool,
    payload_is_zip: bool,
    warnings: Vec<String>,
}

#[derive(Serialize, Clone)]
struct ToolchainDto {
    installed: bool,
    root: String,
    manifest: Option<String>,
}

#[derive(Serialize, Clone)]
struct DefaultsDto {
    package: String,
    label: String,
    version_name: String,
    version_code: u32,
    out_dir: String,
}

#[derive(Serialize, Clone)]
struct InspectDto {
    ok: bool,
    error: Option<String>,
    game: Option<GameDto>,
    toolchain: ToolchainDto,
    defaults: DefaultsDto,
}

fn slug_of(title: &str) -> String {
    let mut s = String::new();
    for c in title.chars() {
        if c.is_ascii_alphanumeric() {
            s.push(c.to_ascii_lowercase());
        } else if c.is_whitespace() || c == '-' || c == '_' {
            if !s.ends_with('-') && !s.is_empty() {
                s.push('-');
            }
        }
    }
    let s = s.trim_matches('-').to_string();
    if s.is_empty() {
        "era-game".into()
    } else if s.len() > 24 {
        s[..24].trim_end_matches('-').to_string()
    } else {
        s
    }
}

/// 版本号默认按「年月日时」抬，保证同一天多次出包也能覆盖安装。
fn default_version_code() -> u32 {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let days = secs / 86_400;
    let (y, m, d) = civil_from_days(days as i64);
    let hour = (secs % 86_400) / 3_600;
    let yy = (y % 100) as u32;
    yy * 1_000_000 + m * 10_000 + d * 100 + hour as u32
}

fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn toolchain_dto() -> ToolchainDto {
    let root = toolchain_root();
    ToolchainDto {
        installed: toolchain_ready(&root),
        root: root.display().to_string(),
        manifest: manifest_path().map(|p| p.display().to_string()),
    }
}

/// 清单从哪儿来：exe 旁边，或 appdata 里放一份。
fn manifest_path() -> Option<PathBuf> {
    if let Ok(p) = std::env::var("ERAPORTER_TOOLCHAIN_MANIFEST") {
        let p = PathBuf::from(p);
        if p.is_file() {
            return Some(p);
        }
    }
    let mut cands = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(d) = exe.parent() {
            cands.push(d.join("toolchain.json"));
        }
    }
    cands.push(appdata().join("toolchain.json"));
    cands.into_iter().find(|p| p.is_file())
}

#[tauri::command]
fn toolchain_status() -> ToolchainDto {
    toolchain_dto()
}

#[tauri::command]
async fn inspect(path: String) -> InspectDto {
    let tc = toolchain_dto();
    let p = PathBuf::from(&path);
    let is_zip = p
        .extension()
        .map(|e| e.to_string_lossy().eq_ignore_ascii_case("zip"))
        .unwrap_or(false);

    let probe = p.clone();
    let info = tauri::async_runtime::spawn_blocking(move || -> Result<ep_game::Game, String> {
        // 压缩包先解到临时目录再探；目录直接探
        let dir = if probe.is_dir() {
            probe.clone()
        } else {
            let tmp = appdata().join("probe").join("input");
            let _ = std::fs::remove_dir_all(&tmp);
            std::fs::create_dir_all(&tmp).map_err(|e| format!("建临时目录失败：{e}"))?;
            let data = std::fs::read(&probe).map_err(|e| format!("读压缩包失败：{e}"))?;
            let ar = ep_apk::zip::parse(&data).map_err(|e| format!("压缩包解析失败：{e}"))?;
            for e in &ar.entries {
                if e.is_dir() {
                    continue;
                }
                let rel = Path::new(&e.name);
                let mut ok = true;
                for c in rel.components() {
                    if !matches!(c, std::path::Component::Normal(_)) {
                        ok = false;
                    }
                }
                if !ok {
                    return Err(format!("压缩包里有不安全的路径：{}", e.name));
                }
                let target = tmp.join(rel);
                if let Some(par) = target.parent() {
                    std::fs::create_dir_all(par).ok();
                }
                let bytes = ar
                    .data_of(&data, e)
                    .map_err(|err| format!("解出 {} 失败：{err}", e.name))?;
                std::fs::write(&target, bytes).ok();
            }
            tmp
        };
        ep_game::detect(&dir)
    })
    .await;

    match info {
        Ok(Ok(g)) => {
            let package = format!("com.eraporter.{}", slug_of(&g.title));
            InspectDto {
                ok: true,
                error: None,
                game: Some(GameDto {
                    root: g.root.display().to_string(),
                    title: g.title.clone(),
                    corpus: g.corpus.display().to_string(),
                    erb_files: g.erb_files,
                    erb_bytes: g.erb_bytes,
                    dirs: g.dirs.clone(),
                    payload_bytes: g.payload_bytes,
                    payload_files: g.payload_files,
                    has_erbc: g.erbc.is_some(),
                    payload_is_zip: is_zip,
                    warnings: g.warnings.clone(),
                }),
                toolchain: tc,
                defaults: DefaultsDto {
                    package,
                    label: g.title.clone(),
                    version_name: "1.0.0".into(),
                    version_code: default_version_code(),
                    out_dir: out_root().display().to_string(),
                },
            }
        }
        Ok(Err(e)) => InspectDto {
            ok: false,
            error: Some(e),
            game: None,
            toolchain: tc,
            defaults: DefaultsDto {
                package: String::new(),
                label: String::new(),
                version_name: "1.0.0".into(),
                version_code: default_version_code(),
                out_dir: out_root().display().to_string(),
            },
        },
        Err(e) => InspectDto {
            ok: false,
            error: Some(e.to_string()),
            game: None,
            toolchain: tc,
            defaults: DefaultsDto {
                package: String::new(),
                label: String::new(),
                version_name: "1.0.0".into(),
                version_code: default_version_code(),
                out_dir: out_root().display().to_string(),
            },
        },
    }
}

#[derive(Deserialize, Clone)]
struct BuildReq {
    input: String,
    out_dir: String,
    package: String,
    label: String,
    version_name: String,
    version_code: u32,
}

#[derive(Serialize, Clone)]
struct ProgressDto {
    phase: String,
    message: String,
    elapsed: u64,
    fraction: f64,
}

#[derive(Serialize, Clone)]
struct DoneDto {
    out_apk: String,
    bytes: u64,
    package: String,
    label: String,
    version_name: String,
    version_code: u32,
    assets_files: usize,
    assets_bytes: u64,
    compiled: bool,
}

#[tauri::command]
async fn start_build(app: AppHandle, req: BuildReq) -> Result<(), String> {
    if req.package.trim().is_empty() {
        return Err("包名不能为空".into());
    }
    let out_dir = PathBuf::from(&req.out_dir);
    let file_name = format!(
        "{}-{}.apk",
        req.package.rsplit('.').next().unwrap_or("game"),
        req.version_name.replace(['/', '\\', ' '], "_")
    );
    let out_apk = out_dir.join(file_name);
    let slug = req.package.rsplit('.').next().unwrap_or("game").to_string();

    let appdata = appdata();
    let opts = BuildOptions {
        input: PathBuf::from(&req.input),
        work: appdata.join("work").join(&slug),
        out_apk,
        base_apk: PathBuf::from("(embedded)"),
        key_der: KEY_DER.to_vec(),
        cert_der: CERT_DER.to_vec(),
        package: req.package.clone(),
        label: req.label.clone(),
        version_name: req.version_name.clone(),
        version_code: req.version_code,
        toolchain: Some(toolchain_root()),
        erbc_dir: None,
        icon_png: None,
        allow_failures: None,
    };

    let app2 = app.clone();
    std::thread::spawn(move || {
        let base_file = appdata.join("base.apk");
        if !base_file.is_file() {
            if let Err(e) = std::fs::create_dir_all(&appdata) {
                let _ = app2.emit("build-error", format!("建数据目录失败：{e}"));
                return;
            }
            if let Err(e) = std::fs::write(&base_file, BASE_APK) {
                let _ = app2.emit("build-error", format!("解出骨架 APK 失败：{e}"));
                return;
            }
        }
        let opts = BuildOptions {
            base_apk: base_file,
            ..opts
        };

        // 内置工具链：第一次真正要编译时展开一次（几秒），以后直接命中
        let tc_root = toolchain_root();
        if !toolchain_ready(&tc_root) {
            let _ = app2.emit(
                "build-progress",
                ProgressDto {
                    phase: "toolchain".into(),
                    message: "展开内置编译器（只需一次）".into(),
                    elapsed: 0,
                    fraction: 0.02,
                },
            );
            let mut tcb = |p: &ep_toolchain::Progress| {
                let _ = app2.emit(
                    "build-progress",
                    ProgressDto {
                        phase: "toolchain".into(),
                        message: format!("展开内置编译器 · {} ({}/{})", p.package, p.index + 1, p.count),
                        elapsed: 0,
                        fraction: 0.02 + 0.06 * p.fraction(),
                    },
                );
            };
            let items: [(&str, &[u8]); 2] = [("jre", TC_JRE), ("erbcc", TC_ERBCC)];
            if let Err(e) = ep_toolchain::install_embedded(&tc_root, &items, &mut tcb) {
                let _ = app2.emit("build-error", e);
                return;
            }
        }

        let emit = app2.clone();
        let mut cb = move |p: ep_game::Progress| {
            let _ = emit.emit(
                "build-progress",
                ProgressDto {
                    phase: phase_name(p.phase).into(),
                    message: p.message,
                    elapsed: p.elapsed,
                    fraction: p.fraction,
                },
            );
        };

        match ep_game::build(&opts, &mut cb) {
            Ok(r) => {
                let _ = app2.emit(
                    "build-done",
                    DoneDto {
                        out_apk: r.out_apk.display().to_string(),
                        bytes: r.bytes,
                        package: r.package,
                        label: r.label,
                        version_name: r.version_name,
                        version_code: r.version_code,
                        assets_files: r.assets_files,
                        assets_bytes: r.assets_bytes,
                        compiled: r.compiled,
                    },
                );
            }
            Err(e) => {
                let _ = app2.emit("build-error", e);
            }
        }
    });

    Ok(())
}

fn phase_name(p: Phase) -> &'static str {
    match p {
        Phase::Inspecting => "inspect",
        Phase::Compiling => "compile",
        Phase::Staging => "stage",
        Phase::Packing => "pack",
        Phase::Done => "done",
    }
}

#[tauri::command]
async fn install_toolchain(app: AppHandle) -> Result<(), String> {
    let manifest = manifest_path().ok_or_else(|| {
        "没有找到工具链清单（toolchain.json）。\n\
         把它放在 exe 旁边，或设置环境变量 ERAPORTER_TOOLCHAIN_MANIFEST 指向它。"
            .to_string()
    })?;
    let root = toolchain_root();
    let app2 = app.clone();
    std::thread::spawn(move || {
        let bytes = match std::fs::read(&manifest) {
            Ok(b) => b,
            Err(e) => {
                let _ = app2.emit("toolchain-error", format!("读清单失败：{e}"));
                return;
            }
        };
        let m = match ep_toolchain::Manifest::parse(&bytes) {
            Ok(m) => m,
            Err(e) => {
                let _ = app2.emit("toolchain-error", e);
                return;
            }
        };
        let emit = app2.clone();
        let mut cb = move |p: &ep_toolchain::Progress| {
            let _ = emit.emit(
                "toolchain-progress",
                ProgressDto {
                    phase: stage_name(p.stage).into(),
                    message: format!("{} {}/{}", p.package, p.index + 1, p.count),
                    elapsed: 0,
                    fraction: p.fraction(),
                },
            );
        };
        match ep_toolchain::install_all(&root, &m, &mut cb) {
            Ok(_) => {
                let _ = app2.emit("toolchain-done", toolchain_dto());
            }
            Err(e) => {
                let _ = app2.emit("toolchain-error", e);
            }
        }
    });
    Ok(())
}

fn stage_name(s: ep_toolchain::Stage) -> &'static str {
    match s {
        ep_toolchain::Stage::Prepare => "准备",
        ep_toolchain::Stage::Downloading => "下载",
        ep_toolchain::Stage::Verifying => "校验",
        ep_toolchain::Stage::Extracting => "解包",
        ep_toolchain::Stage::Done => "完成",
    }
}

/// 用户自己已经有一份 JRE + 编译器时，直接指过来。
#[tauri::command]
async fn use_local_toolchain(dir: String) -> Result<ToolchainDto, String> {
    let p = PathBuf::from(&dir);
    if !toolchain_ready(&p) {
        return Err(format!(
            "{} 里没有 jre/bin/java.exe 或 erbcc/lib：\n\
             需要这样的结构：\n  <目录>/jre/bin/java.exe\n  <目录>/erbcc/lib/*.jar",
            p.display()
        ));
    }
    if p != toolchain_root() {
        // 记一个指针文件，下次启动仍然认它
        let root = toolchain_root();
        std::fs::create_dir_all(&root).map_err(|e| format!("建工具链目录失败：{e}"))?;
        std::fs::write(root.join("local.txt"), p.display().to_string())
            .map_err(|e| format!("写指针失败：{e}"))?;
    }
    Ok(toolchain_dto())
}

#[tauri::command]
fn pick_folder() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("选择 era 游戏目录")
        .pick_folder()
        .map(|p| p.display().to_string())
}

#[tauri::command]
fn pick_archive() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("选择游戏压缩包")
        .add_filter("压缩包", &["zip"])
        .pick_file()
        .map(|p| p.display().to_string())
}

#[tauri::command]
fn pick_toolchain_dir() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("选择本地工具链目录（含 jre/ 与 erbcc/）")
        .pick_folder()
        .map(|p| p.display().to_string())
}

#[tauri::command]
fn pick_out_dir() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("选择 APK 输出目录")
        .pick_folder()
        .map(|p| p.display().to_string())
}

#[tauri::command]
fn reveal(path: String) -> Result<(), String> {
    let p = PathBuf::from(&path);
    #[cfg(windows)]
    {
        let mut cmd = std::process::Command::new("explorer");
        if p.is_file() {
            cmd.arg(format!("/select,{}", p.display()));
        } else {
            cmd.arg(p.display().to_string());
        }
        cmd.spawn().map_err(|e| format!("打开资源管理器失败：{e}"))?;
        return Ok(());
    }
    #[allow(unreachable_code)]
    Err("只支持 Windows".into())
}

fn main() {
    tauri::Builder::default()
        .setup(|app| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.set_title("EraPorter Studio");
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            toolchain_status,
            inspect,
            start_build,
            install_toolchain,
            use_local_toolchain,
            pick_folder,
            pick_archive,
            pick_toolchain_dir,
            pick_out_dir,
            reveal
        ])
        .run(tauri::generate_context!())
        .expect("EraPorter Studio 启动失败");
}
