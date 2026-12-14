//! 断点续传下载器。
//!
//! 落盘形状：
//! ```text
//! <root>/blobs/<id>-<sha前12>.bin        校验通过后的成品
//! <root>/blobs/<id>-<sha前12>.bin.part   下到一半的残片（下次从这里续）
//! <root>/blobs/<id>-<sha前12>.bin.part.json  残片的来源与长度（防止张冠李戴）
//! ```
//! 残片**故意不删**：网络断了、用户关了程序，下次进来直接 `Range: bytes=N-` 续上。

use crate::manifest::Package;
use crate::{Progress, Stage, TcResult};
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

const BUF: usize = 64 * 1024;
/// 进度回调限流：至少隔这么久，或者至少涨这么多字节，才回调一次。
const EMIT_INTERVAL: Duration = Duration::from_millis(120);
const EMIT_BYTES: u64 = 1 << 20;

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
struct PartMeta {
    sha256: String,
    size: u64,
    url: String,
}

pub fn blob_path(root: &Path, pkg: &Package) -> PathBuf {
    let short = &pkg.sha256[..pkg.sha256.len().min(12)];
    root.join("blobs").join(format!("{}-{}.bin", pkg.id, short))
}

fn part_paths(dest: &Path) -> (PathBuf, PathBuf) {
    let part = PathBuf::from(format!("{}.part", dest.display()));
    let meta = PathBuf::from(format!("{}.part.json", dest.display()));
    (part, meta)
}

fn sha256_file(path: &Path) -> TcResult<String> {
    let mut f = std::fs::File::open(path).map_err(|e| format!("打开失败 {}：{e}", path.display()))?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 1 << 20];
    loop {
        let n = f.read(&mut buf).map_err(|e| format!("读失败：{e}"))?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

fn is_loopback(url: &str) -> bool {
    let rest = url.split("://").nth(1).unwrap_or(url);
    let host = rest.split('/').next().unwrap_or("");
    let host = host.rsplit('@').next().unwrap_or(host);
    let host = host.split(':').next().unwrap_or("");
    matches!(host, "localhost" | "127.0.0.1" | "::1" | "[::1]")
}

/// 建 agent：默认走环境变量里的代理，但回环地址绝不走代理（本地测试/自建源）。
fn agent_for(url: &str) -> ureq::Agent {
    let mut b = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(30));
    if !is_loopback(url) {
        if let Ok(p) = std::env::var("HTTPS_PROXY").or_else(|_| std::env::var("http_proxy")) {
            if let Ok(proxy) = ureq::Proxy::new(&p) {
                b = b.proxy(proxy);
            }
        }
    }
    b.build()
}

/// 下载单个包（可续传），返回成品路径。
#[allow(clippy::too_many_arguments)]
pub fn fetch_with_progress(
    root: &Path,
    pkg: &Package,
    overall_before: u64,
    overall_total: u64,
    index: usize,
    count: usize,
    cb: &mut dyn FnMut(&Progress),
) -> TcResult<PathBuf> {
    let dest = blob_path(root, pkg);
    if let Some(dir) = dest.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("建缓存目录失败：{e}"))?;
    }

    // 已经是成品且指纹一致 → 直接过（只做一次哈希，几十 MB 很快）
    if dest.exists() {
        if let Ok(h) = sha256_file(&dest) {
            if h == pkg.sha256 {
                emit(cb, pkg, overall_before + pkg.size, overall_total, index, count, Stage::Verifying, pkg.size, 0, 0.0);
                return Ok(dest);
            }
        }
        let _ = std::fs::remove_file(&dest);
    }

    let (part, meta_path) = part_paths(&dest);
    let mut start = resume_offset(&part, &meta_path, pkg);

    let urls: Vec<String> = std::iter::once(pkg.url.clone())
        .chain(pkg.mirrors.iter().cloned())
        .collect();

    let mut last_err = String::from("没有可用的下载源");
    for url in &urls {
        for attempt in 0..2 {
            match download_once(
                url,
                pkg,
                &part,
                &meta_path,
                &mut start,
                overall_before,
                overall_total,
                index,
                count,
                cb,
            ) {
                Ok(()) => {
                    emit(cb, pkg, overall_before + pkg.size, overall_total, index, count, Stage::Verifying, pkg.size, 0, 0.0);
                    let h = sha256_file(&part)?;
                    if h == pkg.sha256 {
                        std::fs::rename(&part, &dest).map_err(|e| format!("落盘改名失败：{e}"))?;
                        let _ = std::fs::remove_file(&meta_path);
                        return Ok(dest);
                    }
                    // 指纹不符：残片不可信，整份重来
                    let _ = std::fs::remove_file(&part);
                    let _ = std::fs::remove_file(&meta_path);
                    start = 0;
                    last_err = format!("{} 下载内容 sha256 不符（期望 {}）", pkg.id, pkg.sha256);
                }
                Err(e) => {
                    last_err = e;
                    // 同源再试一次，仍失败就换镜像
                    if attempt == 0 {
                        continue;
                    }
                    break;
                }
            }
        }
    }
    Err(format!("{} 下载失败：{last_err}", pkg.id))
}

fn resume_offset(part: &Path, meta_path: &Path, pkg: &Package) -> u64 {
    let Ok(bytes) = std::fs::read(meta_path) else {
        return 0;
    };
    let Ok(meta) = serde_json::from_slice::<PartMeta>(&bytes) else {
        return 0;
    };
    if meta.sha256 != pkg.sha256 || meta.size != pkg.size {
        let _ = std::fs::remove_file(part);
        let _ = std::fs::remove_file(meta_path);
        return 0;
    }
    match std::fs::metadata(part) {
        Ok(m) if m.len() <= pkg.size => m.len(),
        _ => 0,
    }
}

#[allow(clippy::too_many_arguments)]
fn download_once(
    url: &str,
    pkg: &Package,
    part: &Path,
    meta_path: &Path,
    start: &mut u64,
    overall_before: u64,
    overall_total: u64,
    index: usize,
    count: usize,
    cb: &mut dyn FnMut(&Progress),
) -> TcResult<()> {
    let agent = agent_for(url);
    let mut req = agent.get(url);
    if *start > 0 {
        req = req.set("Range", &format!("bytes={}-", *start));
    }
    let resp = req.call().map_err(|e| match e {
        ureq::Error::Status(code, _) => format!("HTTP {code}"),
        other => format!("{other}"),
    })?;

    let status = resp.status();
    let mut from = *start;
    if status == 206 {
        // 服务器接受了续传
    } else if status == 200 {
        // 不支持 Range（或本来就没要）：从 0 重来，整份覆盖
        if *start > 0 {
            from = 0;
            *start = 0;
        }
    } else {
        return Err(format!("HTTP {status}"));
    }

    // 记录残片来源，下次续传前用它判断「这段残片是不是同一份东西」
    let meta = PartMeta {
        sha256: pkg.sha256.clone(),
        size: pkg.size,
        url: url.to_string(),
    };
    if let Ok(body) = serde_json::to_vec(&meta) {
        let _ = std::fs::write(meta_path, body);
    }

    let mut file = std::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .append(from > 0)
        .truncate(from == 0)
        .open(part)
        .map_err(|e| format!("写残片失败：{e}"))?;

    let mut reader = resp.into_reader();
    let mut buf = vec![0u8; BUF];
    let mut done = from;
    let mut last_emit = Instant::now();
    let mut last_bytes = done;
    let mut speed = 0.0f64;

    emit(cb, pkg, overall_before + done, overall_total, index, count, Stage::Downloading, done, from, speed);

    let body_result = (|| -> TcResult<()> {
        loop {
            let n = reader.read(&mut buf).map_err(|e| format!("收数据中断：{e}"))?;
            if n == 0 {
                break;
            }
            file.write_all(&buf[..n])
                .map_err(|e| format!("写盘失败：{e}"))?;
            done += n as u64;
            if done > pkg.size {
                return Err(format!("{} 收到的字节比清单声明多", pkg.id));
            }
            if last_emit.elapsed() >= EMIT_INTERVAL || done - last_bytes >= EMIT_BYTES {
                let dt = last_emit.elapsed().as_secs_f64();
                if dt > 0.0 {
                    let inst = (done - last_bytes) as f64 / dt;
                    speed = if speed == 0.0 { inst } else { speed * 0.7 + inst * 0.3 };
                }
                last_emit = Instant::now();
                last_bytes = done;
                emit(cb, pkg, overall_before + done, overall_total, index, count, Stage::Downloading, done, from, speed);
            }
        }
        file.flush().map_err(|e| format!("刷盘失败：{e}"))
    })();

    // 不管成功还是中途断，都把「残片真实长度」写回 start：
    // 下次同一源重试必须从文件末尾续，否则会把旧字节再写一遍。
    *start = done;
    body_result?;

    if done != pkg.size {
        return Err(format!(
            "{} 只下到 {} / {} 字节（残片已保留，下次续传）",
            pkg.id, done, pkg.size
        ));
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn emit(
    cb: &mut dyn FnMut(&Progress),
    pkg: &Package,
    overall_done: u64,
    overall_total: u64,
    index: usize,
    count: usize,
    stage: Stage,
    package_done: u64,
    resumed_from: u64,
    speed_bps: f64,
) {
    cb(&Progress {
        stage,
        package: pkg.id.clone(),
        index,
        count,
        package_done,
        package_total: pkg.size,
        overall_done,
        overall_total,
        speed_bps,
        resumed_from,
    });
}
