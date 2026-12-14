//! 离线工具链的「按需下载」：清单驱动 + 断点续传 + 进度回调。
//!
//! 为什么要单独一个 crate：慢轨（Kotlin erbcc）需要一份 JRE + 一个 uber-jar，
//! 这两样不进安装包，首启后台拉。拉的过程中必须能暂停/续传/换镜像/校验，
//! 这些逻辑跟 APK 打包无关，独立出来才能在 CLI 里单独压测。
//!
//! 另有一条**内置**通道（[`install_embedded`]）：字节直接编译进 exe，
//! 落盘 + 解包就完事，一个字节网络流量都不需要。桌面壳默认走这条。


pub mod download;
pub mod extract;
pub mod manifest;

use std::path::{Path, PathBuf};

pub use manifest::{Manifest, Package};

/// 全 crate 统一的错误形状：一句话能直接展示给用户。
pub type TcResult<T> = std::result::Result<T, String>;

/// 进度所处阶段。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    /// 正在准备（探测已有分片、算起点）。
    Prepare,
    Downloading,
    /// 落盘后校验 sha256。
    Verifying,
    /// 解包（zip 类包）。
    Extracting,
    /// 该包完成。
    Done,
}

/// 一次进度回调。UI 拿这个画进度条/算 ETA。
#[derive(Debug, Clone)]
pub struct Progress {
    pub stage: Stage,
    pub package: String,
    pub index: usize,
    pub count: usize,
    /// 当前包已下载字节。
    pub package_done: u64,
    pub package_total: u64,
    /// 所有包合计已下载字节（进度条主数值）。
    pub overall_done: u64,
    pub overall_total: u64,
    /// 瞬时速度（字节/秒）；准备/校验阶段为 0。
    pub speed_bps: f64,
    /// 本次是从第几个字节续上的（0 = 全新下载）。
    pub resumed_from: u64,
}

impl Progress {
    /// 0.0 ~ 1.0，UI 直接用。
    pub fn fraction(&self) -> f64 {
        if self.overall_total == 0 {
            0.0
        } else {
            (self.overall_done as f64 / self.overall_total as f64).clamp(0.0, 1.0)
        }
    }

    /// 预计剩余秒数；速度未知时返回 `None`。
    pub fn eta_secs(&self) -> Option<u64> {
        if self.speed_bps < 1.0 || self.overall_done >= self.overall_total {
            return None;
        }
        let left = (self.overall_total - self.overall_done) as f64;
        Some((left / self.speed_bps).ceil() as u64)
    }
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct Stamp {
    pub manifest_version: String,
    /// 每个包 id → 落盘绝对路径（文件包指向 .bin，zip 包指向解包目录）。
    pub installed: Vec<(String, String)>,
}

/// 清单里所有包是否都已就位（只看印章 + 文件存在，不重算 sha）。
pub fn is_installed(root: &Path, m: &Manifest) -> bool {
    let Some(st) = read_stamp(root) else {
        return false;
    };
    if st.manifest_version != m.version || st.installed.len() != m.packages.len() {
        return false;
    }
    st.installed
        .iter()
        .all(|(id, p)| m.packages.iter().any(|k| &k.id == id) && Path::new(p).exists())
}

pub fn read_stamp(root: &Path) -> Option<Stamp> {
    let p = root.join("toolchain.stamp.json");
    let bytes = std::fs::read(p).ok()?;
    serde_json::from_slice(&bytes).ok()
}

pub(crate) fn write_stamp(root: &Path, st: &Stamp) -> TcResult<()> {
    std::fs::create_dir_all(root).map_err(|e| format!("建工具链目录失败：{e}"))?;
    let p = root.join("toolchain.stamp.json");
    let body = serde_json::to_vec_pretty(st).map_err(|e| format!("写印章失败：{e}"))?;
    std::fs::write(p, body).map_err(|e| format!("写印章失败：{e}"))
}

/// 把清单里的所有包下载/解包到 `root`。已就位的包会跳过。
///
/// `cb` 会被高频调用（限流后约 10 次/秒），UI 里直接更新进度条即可。
pub fn install_all(
    root: &Path,
    m: &Manifest,
    cb: &mut dyn FnMut(&Progress),
) -> TcResult<Vec<PathBuf>> {
    std::fs::create_dir_all(root).map_err(|e| format!("建工具链目录失败：{e}"))?;
    let overall_total: u64 = m.packages.iter().map(|p| p.size).sum();
    let mut overall_done = 0u64;
    let mut out = Vec::new();
    let mut installed: Vec<(String, String)> = Vec::new();
    let count = m.packages.len();

    for (i, pkg) in m.packages.iter().enumerate() {
        let base = Progress {
            stage: Stage::Prepare,
            package: pkg.id.clone(),
            index: i,
            count,
            package_done: 0,
            package_total: pkg.size,
            overall_done,
            overall_total,
            speed_bps: 0.0,
            resumed_from: 0,
        };
        cb(&base);

        let path = download::fetch_with_progress(
            root,
            pkg,
            overall_done,
            overall_total,
            i,
            count,
            cb,
        )?;
        overall_done += pkg.size;

        // zip 包解出来，最终「装好的东西」是目录
        let final_path = if pkg.kind == "zip" {
            let dir = root.join("unpacked").join(&pkg.id);
            cb(&Progress {
                stage: Stage::Extracting,
                overall_done,
                package_done: pkg.size,
                ..base.clone()
            });
            extract::extract_zip(&path, &dir)?;
            dir
        } else {
            path
        };

        cb(&Progress {
            stage: Stage::Done,
            overall_done,
            package_done: pkg.size,
            ..base.clone()
        });
        installed.push((pkg.id.clone(), final_path.display().to_string()));
        out.push(final_path);
    }

    write_stamp(
        root,
        &Stamp {
            manifest_version: m.version.clone(),
            installed,
        },
    )?;
    Ok(out)
}

/// 内置工具链：字节是编译进 exe 的，落盘 + 解包即可，不走网络。
///
/// `items` 是 `(id, zip 字节)`，id 决定解包落点 `<root>/unpacked/<id>`。
/// 已经解好的会跳过（幂等），所以每次打包前无脑调一次也不会重复干活。
pub fn install_embedded(
    root: &Path,
    items: &[(&str, &[u8])],
    cb: &mut dyn FnMut(&Progress),
) -> TcResult<Vec<PathBuf>> {
    std::fs::create_dir_all(root).map_err(|e| format!("建工具链目录失败：{e}"))?;
    let overall_total: u64 = items.iter().map(|(_, b)| b.len() as u64).sum();
    let mut overall_done = 0u64;
    let count = items.len();
    let mut out = Vec::new();
    let mut installed: Vec<(String, String)> = Vec::new();

    for (i, (id, bytes)) in items.iter().enumerate() {
        let total = bytes.len() as u64;
        let base = Progress {
            stage: Stage::Prepare,
            package: (*id).to_string(),
            index: i,
            count,
            package_done: 0,
            package_total: total,
            overall_done,
            overall_total,
            speed_bps: 0.0,
            resumed_from: 0,
        };
        cb(&base);

        let blob = root.join("blobs").join(format!("{id}.zip"));
        if let Some(p) = blob.parent() {
            std::fs::create_dir_all(p).map_err(|e| format!("建缓存目录失败：{e}"))?;
        }
        let same = std::fs::metadata(&blob).map(|m| m.len() == total).unwrap_or(false);
        if !same {
            std::fs::write(&blob, bytes).map_err(|e| format!("写出内置包失败：{e}"))?;
        }
        overall_done += total;

        cb(&Progress {
            stage: Stage::Extracting,
            overall_done,
            package_done: total,
            ..base.clone()
        });
        let dir = root.join("unpacked").join(id);
        extract::extract_zip(&blob, &dir)?;

        cb(&Progress {
            stage: Stage::Done,
            overall_done,
            package_done: total,
            ..base.clone()
        });
        installed.push(((*id).to_string(), dir.display().to_string()));
        out.push(dir);
    }

    write_stamp(
        root,
        &Stamp {
            manifest_version: "embedded".to_string(),
            installed,
        },
    )?;
    Ok(out)
}
