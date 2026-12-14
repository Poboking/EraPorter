//! EraPorter 打包命令行：探测 / 造密钥 / 改身份并签名。
//!
//! 这一层刻意很薄 —— 所有逻辑都在 `ep-apk` 与 `ep-sign` 里，
//! CLI 只做参数解析与 IO，方便桌面壳（Tauri）直接调库而不是调进程。

use ep_apk::pack::{build_plan, detect, write_apk, Identity};
use ep_sign::{sign_plan, ApkSigner, KeyMaterial, SignerOptions};
use serde_json::json;
use std::path::PathBuf;
use std::process::ExitCode;

fn usage() -> String {
    r#"ep-cli —— EraPorter APK 打包器

用法：
  ep-cli detect <apk>
  ep-cli keygen <out-dir> [--cn NAME] [--bits N] [--days N]
  ep-cli pack --base <apk> --out <apk> --key <key.der> --cert <cert.der> --package <新包名>
              [--label 显示名] [--version-name 版本名] [--version-code 整数]
              [--old-package 旧包名] [--icon 图标.png] [--icon-entry 条目名]...
              [--asset zip内路径=本地文件]... [--no-v1]
  ep-cli toolchain --manifest <清单.json> --dest <工具链目录>
  ep-cli build --input <游戏目录或.zip> --out <apk> --package <包名> [--label 名称]
               [--version-name 1.0.0] [--version-code 26121418]
               [--base <骨架.apk>] [--key <key.der>] [--cert <cert.der>]
               [--toolchain <工具链目录>] [--erbc <现成 erbc 目录>]

退出码：0 成功 · 1 失败 · 2 参数错误
"#
    .to_string()
}

struct Args {
    cmd: String,
    positional: Vec<String>,
    flags: Vec<(String, String)>,
}

fn parse_args() -> Result<Args, String> {
    let argv: Vec<String> = std::env::args().skip(1).collect();
    if argv.is_empty() {
        return Err("缺少子命令".into());
    }
    let cmd = argv[0].clone();
    let mut positional = Vec::new();
    let mut flags = Vec::new();
    let mut i = 1usize;
    while i < argv.len() {
        let a = &argv[i];
        if let Some(rest) = a.strip_prefix("--") {
            let (k, v) = match rest.split_once('=') {
                Some((k, v)) => (k.to_string(), v.to_string()),
                None => {
                    let v = argv.get(i + 1).cloned().unwrap_or_default();
                    i += 1;
                    (rest.to_string(), v)
                }
            };
            flags.push((k, v));
        } else {
            positional.push(a.clone());
        }
        i += 1;
    }
    Ok(Args {
        cmd,
        positional,
        flags,
    })
}

impl Args {
    fn get(&self, key: &str) -> Option<String> {
        self.flags
            .iter()
            .rev()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v.clone())
    }

    fn all(&self, key: &str) -> Vec<String> {
        self.flags
            .iter()
            .filter(|(k, _)| k == key)
            .map(|(_, v)| v.clone())
            .collect()
    }

    fn has(&self, key: &str) -> bool {
        self.flags.iter().any(|(k, _)| k == key)
    }

    fn need(&self, key: &str) -> Result<String, String> {
        self.get(key).ok_or_else(|| format!("缺少 --{key}"))
    }
}

fn main() -> ExitCode {
    let args = match parse_args() {
        Ok(a) => a,
        Err(e) => {
            eprintln!("参数错误：{e}\n\n{}", usage());
            return ExitCode::from(2);
        }
    };
    let r = match args.cmd.as_str() {
        "detect" => cmd_detect(&args),
        "keygen" => cmd_keygen(&args),
        "pack" => cmd_pack(&args),
        "toolchain" => cmd_toolchain(&args),
        "build" => cmd_build(&args),
        "help" | "-h" | "--help" => {
            println!("{}", usage());
            Ok(())
        }
        other => Err(format!("未知子命令：{other}")),
    };
    match r {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("失败：{e}");
            ExitCode::from(1)
        }
    }
}

fn cmd_detect(a: &Args) -> Result<(), String> {
    let path = a.positional.first().ok_or("缺少 apk 路径")?;
    let bytes = std::fs::read(path).map_err(|e| format!("读 {path} 失败：{e}"))?;
    let d = detect(&bytes).map_err(|e| e.to_string())?;
    let v = json!({
        "package": d.package,
        "versionCode": d.version_code,
        "versionName": d.version_name,
        "minSdk": d.min_sdk,
        "labels": d.labels,
    });
    println!("{}", serde_json::to_string_pretty(&v).unwrap());
    Ok(())
}

fn cmd_keygen(a: &Args) -> Result<(), String> {
    let dir = a.positional.first().ok_or("缺少输出目录")?;
    let cn = a.get("cn").unwrap_or_else(|| "EraPorter".to_string());
    let bits: usize = a.get("bits").unwrap_or_else(|| "2048".into()).parse().unwrap_or(2048);
    let days: u32 = a.get("days").unwrap_or_else(|| "36500".into()).parse().unwrap_or(36500);
    std::fs::create_dir_all(dir).map_err(|e| format!("建目录失败：{e}"))?;
    let km = KeyMaterial::generate(bits, &cn, days).map_err(|e| e.to_string())?;
    let key_path = PathBuf::from(dir).join("eraporter.key.der");
    let cert_path = PathBuf::from(dir).join("eraporter.crt.der");
    let pem_path = PathBuf::from(dir).join("eraporter.crt.pem");
    std::fs::write(&key_path, km.private_pkcs8_der().map_err(|e| e.to_string())?)
        .map_err(|e| format!("写私钥失败：{e}"))?;
    std::fs::write(&cert_path, &km.cert_der).map_err(|e| format!("写证书失败：{e}"))?;
    std::fs::write(&pem_path, km.cert_pem()).map_err(|e| format!("写 PEM 失败：{e}"))?;
    println!(
        "{}",
        serde_json::to_string_pretty(&json!({
            "key": key_path.display().to_string(),
            "cert": cert_path.display().to_string(),
            "certPem": pem_path.display().to_string(),
            "bits": bits,
            "sha256": ep_sign::sha256_hex(&km.cert_der),
        }))
        .unwrap()
    );
    Ok(())
}

fn cmd_pack(a: &Args) -> Result<(), String> {
    let base_path = a.need("base")?;
    let out_path = a.need("out")?;
    let key_path = a.need("key")?;
    let cert_path = a.need("cert")?;
    let new_package = a.need("package")?;

    let base = std::fs::read(&base_path).map_err(|e| format!("读基础包失败：{e}"))?;
    let det = detect(&base).map_err(|e| e.to_string())?;
    let old_package = a.get("old-package").unwrap_or_else(|| det.package.clone());

    let icon = match a.get("icon") {
        Some(p) => Some(std::fs::read(&p).map_err(|e| format!("读图标失败：{e}"))?),
        None => None,
    };
    let icon_entries = a.all("icon-entry");

    let id = Identity {
        old_package,
        new_package: new_package.clone(),
        old_version_name: Some(det.version_name.clone()),
        new_version_name: a.get("version-name"),
        new_version_code: a
            .get("version-code")
            .and_then(|v| v.parse::<u32>().ok())
            .unwrap_or(0),
        old_labels: det.labels.clone(),
        new_label: a.get("label"),
        icon_png: icon,
        icon_entries,
    };

    let mut assets: Vec<(String, PathBuf)> = Vec::new();
    for spec in a.all("asset") {
        let (zname, local) = spec
            .split_once('=')
            .ok_or_else(|| format!("--asset 需要 zip路径=本地文件，收到 {spec}"))?;
        assets.push((zname.to_string(), PathBuf::from(local)));
    }

    let plan = build_plan(&base, &id, &assets).map_err(|e| e.to_string())?;

    let key_der = std::fs::read(&key_path).map_err(|e| format!("读私钥失败：{e}"))?;
    let cert_der = std::fs::read(&cert_path).map_err(|e| format!("读证书失败：{e}"))?;
    let km = KeyMaterial::from_pkcs8_der(&key_der, cert_der).map_err(|e| e.to_string())?;

    let mut opts = SignerOptions::default();
    opts.min_sdk = det.min_sdk.max(1);
    if a.has("no-v1") {
        opts.v1 = false;
    }
    let signer = ApkSigner::new(km, opts);

    let f = std::fs::File::create(&out_path).map_err(|e| format!("建输出文件失败：{e}"))?;
    let w = std::io::BufWriter::with_capacity(1 << 20, f);
    let size = sign_plan(&plan, &signer, w).map_err(|e| e.to_string())?;

    // 回读自检：新包必须能被我们自己解析，且身份确实变了。
    let out_bytes = std::fs::read(&out_path).map_err(|e| format!("回读失败：{e}"))?;
    let det2 = detect(&out_bytes).map_err(|e| format!("回读解析失败：{e}"))?;
    if det2.package != new_package {
        return Err(format!(
            "自检失败：回读包名是 {}，期望 {}",
            det2.package, new_package
        ));
    }
    if out_bytes.len() as u64 != size {
        return Err(format!(
            "自检失败：写出 {size} 字节，实际 {}",
            out_bytes.len()
        ));
    }

    println!(
        "{}",
        serde_json::to_string_pretty(&json!({
            "out": out_path,
            "bytes": size,
            "package": det2.package,
            "oldPackage": det.package,
            "versionCode": det2.version_code,
            "versionName": det2.version_name,
            "labels": det2.labels,
            "entries": plan.entries.len(),
            "sha256": ep_sign::sha256_hex(&out_bytes),
        }))
        .unwrap()
    );
    Ok(())
}

/// `write_apk` 也暴露给后续「不加签名」的调试路径。
#[allow(dead_code)]
fn write_unsigned(plan: &ep_apk::Plan, out: &str) -> Result<(), String> {
    let f = std::fs::File::create(out).map_err(|e| e.to_string())?;
    write_apk(plan, None, std::io::BufWriter::new(f)).map_err(|e| e.to_string())?;
    Ok(())
}

// ---------------------------------------------------------------- 工具链下载

const BAR_WIDTH: usize = 26;

fn cmd_build(a: &Args) -> Result<(), String> {
    let input = PathBuf::from(a.need("input")?);
    let out = PathBuf::from(a.need("out")?);
    let package = a.need("package")?;
    let label = a.get("label").unwrap_or_else(|| package.clone());
    let version_name = a.get("version-name").unwrap_or_else(|| "1.0.0".into());
    let version_code: u32 = a
        .get("version-code")
        .and_then(|v| v.parse().ok())
        .unwrap_or(26121418);

    let base_path = a.get("base").unwrap_or_else(|| {
        concat!(env!("CARGO_MANIFEST_DIR"), "/../../resources/base/base.apk").to_string()
    });
    let key_path = a.get("key").unwrap_or_else(|| {
        concat!(env!("CARGO_MANIFEST_DIR"), "/../../resources/keys/eraporter.key.der").to_string()
    });
    let cert_path = a.get("cert").unwrap_or_else(|| {
        concat!(env!("CARGO_MANIFEST_DIR"), "/../../resources/keys/eraporter.crt.der").to_string()
    });

    let key_der = std::fs::read(&key_path).map_err(|e| format!("读私钥失败：{e}"))?;
    let cert_der = std::fs::read(&cert_path).map_err(|e| format!("读证书失败：{e}"))?;
    let work = a
        .get("work")
        .map(PathBuf::from)
        .unwrap_or_else(|| out.parent().unwrap_or(std::path::Path::new(".")).join("ep-work"));

    let opts = ep_game::BuildOptions {
        input,
        work,
        out_apk: out.clone(),
        base_apk: PathBuf::from(base_path),
        key_der,
        cert_der,
        package: package.clone(),
        label,
        version_name,
        version_code,
        toolchain: a.get("toolchain").map(PathBuf::from),
        erbc_dir: a.get("erbc").map(PathBuf::from),
        icon_png: None,
        allow_failures: a.get("allow-failures").map(PathBuf::from),
    };

    let mut last_phase = String::new();
    let mut cb = |p: ep_game::Progress| {
        let ph = format!("{:?}", p.phase);
        if ph != last_phase {
            last_phase = ph;
            println!();
        }
        if p.phase == ep_game::Phase::Compiling {
            eprint!("\r[编译 {:>4}s] {:<70}", p.elapsed, truncate(&p.message, 70));
        } else {
            println!("· {}", p.message);
        }
    };
    let r = ep_game::build(&opts, &mut cb)?;
    println!();
    println!(
        "{}",
        serde_json::to_string_pretty(&json!({
            "apk": r.out_apk.display().to_string(),
            "bytes": r.bytes,
            "package": r.package,
            "label": r.label,
            "versionName": r.version_name,
            "versionCode": r.version_code,
            "assetsFiles": r.assets_files,
            "assetsBytes": r.assets_bytes,
            "compiled": r.compiled,
        }))
        .unwrap()
    );
    Ok(())
}

fn truncate(s: &str, n: usize) -> String {
    let chars: Vec<char> = s.chars().collect();
    if chars.len() <= n {
        return s.to_string();
    }
    chars[chars.len() - n..].iter().collect()
}

fn cmd_toolchain(a: &Args) -> Result<(), String> {
    let manifest_path = a.need("manifest")?;
    let dest = a.need("dest")?;
    let bytes =
        std::fs::read(&manifest_path).map_err(|e| format!("读清单 {manifest_path} 失败：{e}"))?;
    let m = ep_toolchain::Manifest::parse(&bytes)?;
    let root = std::path::Path::new(&dest);

    if ep_toolchain::is_installed(root, &m) {
        println!("工具链已就绪（清单 {}），跳过下载：{dest}", m.version);
        return Ok(());
    }

    print!("\x1b[?25l"); // 藏光标，避免进度条闪烁
    let mut resumed_once = 0u64;
    let mut cb = |p: &ep_toolchain::Progress| {
        if p.resumed_from > 0 && p.stage == ep_toolchain::Stage::Downloading {
            resumed_once = p.resumed_from;
        }
        render_progress(p);
    };
    let r = ep_toolchain::install_all(root, &m, &mut cb);
    print!("\x1b[?25h"); // 恢复光标
    println!();
    let paths = r?;
    println!(
        "工具链就绪：{} 个包，合计 {:.1} MB",
        paths.len(),
        m.total_bytes() as f64 / (1024.0 * 1024.0)
    );
    if resumed_once > 0 {
        println!(
            "（本次有断点续传，从 {:.1} MB 处接上）",
            resumed_once as f64 / (1024.0 * 1024.0)
        );
    }
    Ok(())
}

fn render_progress(p: &ep_toolchain::Progress) {
    use std::io::Write as _;
    let frac = p.fraction();
    let filled = ((frac * BAR_WIDTH as f64).round() as usize).min(BAR_WIDTH);
    let bar: String = "#".repeat(filled) + &".".repeat(BAR_WIDTH - filled);
    let eta = match p.eta_secs() {
        Some(s) => format!("{:02}:{:02}", s / 60, s % 60),
        None => "--:--".to_string(),
    };
    let stage = match p.stage {
        ep_toolchain::Stage::Prepare => "准备",
        ep_toolchain::Stage::Downloading => "下载",
        ep_toolchain::Stage::Verifying => "校验",
        ep_toolchain::Stage::Extracting => "解包",
        ep_toolchain::Stage::Done => "完成",
    };
    let mb = 1024.0 * 1024.0;
    let tag = if p.stage == ep_toolchain::Stage::Downloading && p.resumed_from > 0 {
        format!("{} 续传自{:.1}MB", p.package, p.resumed_from as f64 / mb)
    } else {
        p.package.clone()
    };
    let mut out = std::io::stdout();
    let _ = write!(
        out,
        "\r[{}] {:5.1}%  {:7.1}/{:7.1} MB  {:6.2} MB/s  ETA {}  {} {} ({}/{})   ",
        bar,
        frac * 100.0,
        p.overall_done as f64 / mb,
        p.overall_total as f64 / mb,
        p.speed_bps / mb,
        eta,
        stage,
        tag,
        p.index + 1,
        p.count
    );
    let _ = out.flush();
}
