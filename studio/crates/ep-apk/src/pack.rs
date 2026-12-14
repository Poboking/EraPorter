//! 打包：把「基础 APK + 身份改写 + 附加资源」变成一个新的、结构正确的 APK。
//!
//! 分工：本模块只管 ZIP 结构与 AXML/arsc 的字节改写；签名材料由 `ep-sign` 提供，
//! 通过 [`BlockSigner`] 回调注入 APK Signing Block。

use crate::error::{format_err, invalid, ApkError, Result};
use crate::zip::{self, EntryMeta, Feed, ZipWriter};
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::path::PathBuf;

/// 要替换的身份。`old_*` 是基础包里现有的值（由 `slots.json` 或自动探测给出）。
#[derive(Debug, Clone, Default)]
pub struct Identity {
    pub old_package: String,
    pub new_package: String,
    pub old_version_name: Option<String>,
    pub new_version_name: Option<String>,
    /// 0 = 不改
    pub new_version_code: u32,
    /// 基础包里出现过的应用名（可能有多个语言变体）。
    pub old_labels: Vec<String>,
    pub new_label: Option<String>,
    /// 用户自选图标（PNG 原始字节）。
    pub icon_png: Option<Vec<u8>>,
    /// 要覆盖的图标条目名（由 slots 清单给出）。
    pub icon_entries: Vec<String>,
}

/// 条目数据来源。
#[derive(Debug, Clone)]
pub enum Payload {
    /// 已在内存、已是「最终要写的字节」（已压缩或 STORED 原样）。
    Bytes(Vec<u8>),
    /// 磁盘文件（一律 STORED，流式拷贝，不进内存）。
    File(PathBuf),
}

#[derive(Debug, Clone)]
pub struct PlannedEntry {
    pub name: String,
    pub compress: bool,
    pub align: Option<u32>,
    pub payload: Payload,
    pub crc32: u32,
    /// 未压缩长度（v1 摘要与 zip 头都要）。
    pub uncompressed_size: u64,
    pub compressed_size: u64,
    /// 未压缩数据的 SHA-256（v1 JAR 签名用）。
    pub sha256: [u8; 32],
    pub mod_time: u16,
    pub mod_date: u16,
    pub external_attr: u32,
    pub extra: Vec<u8>,
}

impl PlannedEntry {
    /// 从「未压缩字节」造条目：按需压缩并算好 CRC / 摘要。
    pub fn from_plain(
        name: &str,
        data: &[u8],
        compress: bool,
        mod_time: u16,
        mod_date: u16,
    ) -> Result<PlannedEntry> {
        let sha = {
            let mut h = Sha256::new();
            h.update(data);
            let d = h.finalize();
            let mut out = [0u8; 32];
            out.copy_from_slice(&d);
            out
        };
        let crc = crc32fast::hash(data);
        let payload = if compress { deflate(data)? } else { data.to_vec() };
        Ok(PlannedEntry {
            name: name.to_string(),
            compress,
            align: alignment_for(name, compress),
            compressed_size: payload.len() as u64,
            payload: Payload::Bytes(payload),
            crc32: crc,
            uncompressed_size: data.len() as u64,
            sha256: sha,
            mod_time,
            mod_date,
            external_attr: 0o100644 << 16,
            extra: Vec::new(),
        })
    }
}

pub fn deflate(data: &[u8]) -> Result<Vec<u8>> {
    use flate2::write::DeflateEncoder;
    use flate2::Compression;
    let mut e = DeflateEncoder::new(Vec::with_capacity(data.len() / 2), Compression::new(6));
    e.write_all(data)?;
    Ok(e.finish()?)
}

pub fn inflate(data: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    let mut d = flate2::read::DeflateDecoder::new(data);
    d.read_to_end(&mut out)?;
    Ok(out)
}

/// APK 对齐口径：STORED 至少 4 字节；`lib/*.so` 4096（覆盖 Android 6~14 的 `extractNativeLibs=false`）。
fn alignment_for(name: &str, compress: bool) -> Option<u32> {
    if compress {
        return None;
    }
    if name.starts_with("lib/") && name.ends_with(".so") {
        Some(4096)
    } else {
        Some(4)
    }
}

/// `META-INF/` 下的旧签名文件：重建时必须先剔掉，否则 v2/v3 摘要算不干净。
pub fn is_signature_entry(name: &str) -> bool {
    let upper = name.to_ascii_uppercase();
    if !upper.starts_with("META-INF/") {
        return false;
    }
    let base = &upper["META-INF/".len()..];
    if base.contains('/') {
        return false;
    }
    base == "MANIFEST.MF"
        || base.ends_with(".SF")
        || base.ends_with(".RSA")
        || base.ends_with(".DSA")
        || base.ends_with(".EC")
}

pub struct Plan {
    pub entries: Vec<PlannedEntry>,
    pub comment: Vec<u8>,
    /// 基础包里的原始身份读数（便于上层回报）。
    pub detected: Detected,
}

#[derive(Debug, Clone, Default)]
pub struct Detected {
    pub package: String,
    pub version_code: u32,
    pub version_name: String,
    pub min_sdk: u32,
    pub labels: Vec<String>,
}

/// 从基础 APK 读出当前身份（不要求调用方先知道任何值）。
pub fn detect(base: &[u8]) -> Result<Detected> {
    let ar = zip::parse(base)?;
    let m = ar
        .find("AndroidManifest.xml")
        .ok_or_else(|| ApkError::Invalid("不是 APK：缺 AndroidManifest.xml".into()))?;
    let axml = ar.data_of(base, m)?;
    let package = crate::axml::read_package_name(&axml)?;
    let version_code = crate::axml::read_int_attr(&axml, crate::axml::ATTR_VERSION_CODE, "versionCode")?;
    let min_sdk = crate::axml::read_min_sdk(&axml)?;
    let version_name = read_string_attr(&axml, crate::axml::ATTR_VERSION_NAME).unwrap_or_default();
    let labels = read_labels(base, &ar).unwrap_or_default();
    Ok(Detected {
        package,
        version_code,
        version_name,
        min_sdk,
        labels,
    })
}

fn read_string_attr(axml: &[u8], res_id: u32) -> Result<String> {
    let hits = crate::axml::attr_offsets(axml, res_id)?;
    let Some(&(off, _)) = hits.first() else {
        return format_err("找不到该字符串属性");
    };
    // 属性记录起点 = data 偏移 - 16；rawValue 在 +8。
    let a = off - 16;
    let raw = zip::read_u32(axml, a + 8)? as usize;
    let (pool_off, pool_size) = crate::pool::pool_bounds(axml)?;
    let pool = crate::pool::StringPool::parse(&axml[pool_off..pool_off + pool_size])?;
    // data 字段也是字符串池下标（对 TYPE_STRING 而言）
    let idx = if raw != 0xFFFF_FFFF {
        raw
    } else {
        zip::read_u32(axml, off)? as usize
    };
    pool.strings
        .get(idx)
        .cloned()
        .ok_or_else(|| ApkError::Format("字符串属性下标越界".into()))
}

/// 从 arsc 全局字符串池里抓应用名：先读 manifest 的 label 引用，再按资源 ID 反查所有配置下的值。
fn read_labels(base: &[u8], ar: &zip::Archive) -> Result<Vec<String>> {
    let Some(m) = ar.find("AndroidManifest.xml") else {
        return Ok(Vec::new());
    };
    let axml = ar.data_of(base, m)?;
    let Some(label_ref) = crate::axml::read_ref_attr(&axml, crate::axml::ATTR_LABEL)? else {
        return Ok(Vec::new());
    };
    let Some(e) = ar.find("resources.arsc") else {
        return Ok(Vec::new());
    };
    let arsc = ar.data_of(base, e)?;
    crate::arsc::string_values(&arsc, label_ref)
}

/// 建计划：基础包 → 新身份的条目列表。
pub fn build_plan(
    base: &[u8],
    id: &Identity,
    extra: &[(String, PathBuf)],
) -> Result<Plan> {
    let ar = zip::parse(base)?;
    let detected = detect(base)?;
    let mut out: Vec<PlannedEntry> = Vec::with_capacity(ar.entries.len() + extra.len() + 4);

    for e in &ar.entries {
        if is_signature_entry(&e.name) {
            continue;
        }
        if e.is_dir() {
            // 目录条目对 Android 无意义，且会干扰对齐计数，直接丢。
            continue;
        }

        let mod_time = e.mod_time;
        let mod_date = e.mod_date;

        if e.name == "AndroidManifest.xml" {
            let plain = ar.data_of(base, e)?;
            let patched = patch_manifest(&plain, id)?;
            let mut pe =
                PlannedEntry::from_plain(&e.name, &patched, e.is_stored() == false, mod_time, mod_date)?;
            pe.align = alignment_for(&e.name, pe.compress);
            out.push(pe);
            continue;
        }
        if e.name == "resources.arsc" {
            let plain = ar.data_of(base, e)?;
            let patched = patch_arsc(&plain, id)?;
            // resources.arsc 必须 STORED（平台要求），此处强制。
            let mut pe = PlannedEntry::from_plain(&e.name, &patched, false, mod_time, mod_date)?;
            pe.align = Some(4);
            out.push(pe);
            continue;
        }
        if id.icon_png.is_some() && id.icon_entries.iter().any(|n| *n == e.name) {
            let png = id.icon_png.as_ref().unwrap();
            let mut pe = PlannedEntry::from_plain(&e.name, png, false, mod_time, mod_date)?;
            pe.align = Some(4);
            out.push(pe);
            continue;
        }

        let raw = ar.raw_data(base, e)?;
        let sha = digest_of_uncompressed(&ar, base, e, raw)?;
        out.push(PlannedEntry {
            name: e.name.clone(),
            compress: !e.is_stored(),
            align: alignment_for(&e.name, !e.is_stored()),
            payload: Payload::Bytes(raw.to_vec()),
            crc32: e.crc32,
            uncompressed_size: e.uncompressed_size,
            compressed_size: e.compressed_size,
            sha256: sha,
            mod_time,
            mod_date,
            external_attr: e.external_attr,
            extra: e.extra.clone(),
        });
    }

    for (name, path) in extra {
        if out.iter().any(|p| &p.name == name) {
            return invalid(format!("附加资源与已有条目重名：{name}"));
        }
        let (crc, size, sha) = scan_file(path)?;
        if size > u32::MAX as u64 {
            return invalid(format!("单个条目超过 4 GiB：{name}"));
        }
        out.push(PlannedEntry {
            name: name.clone(),
            compress: false,
            align: alignment_for(name, false),
            payload: Payload::File(path.clone()),
            crc32: crc,
            uncompressed_size: size,
            compressed_size: size,
            sha256: sha,
            mod_time: 0,
            mod_date: 0x21, // 1980-01-01
            external_attr: 0o100644 << 16,
            extra: Vec::new(),
        });
    }

    Ok(Plan {
        entries: out,
        comment: ar.comment.clone(),
        detected,
    })
}

fn digest_of_uncompressed(
    ar: &zip::Archive,
    base: &[u8],
    e: &zip::Entry,
    raw: &[u8],
) -> Result<[u8; 32]> {
    let mut h = Sha256::new();
    if e.method == 0 {
        h.update(raw);
    } else {
        let plain = ar.data_of(base, e)?;
        h.update(&plain);
    }
    let d = h.finalize();
    let mut out = [0u8; 32];
    out.copy_from_slice(&d);
    Ok(out)
}

fn scan_file(path: &PathBuf) -> Result<(u32, u64, [u8; 32])> {
    let mut f = std::fs::File::open(path)?;
    let mut buf = vec![0u8; 1 << 20];
    let mut crc = crc32fast::Hasher::new();
    let mut h = Sha256::new();
    let mut size = 0u64;
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        crc.update(&buf[..n]);
        h.update(&buf[..n]);
        size += n as u64;
    }
    let d = h.finalize();
    let mut sha = [0u8; 32];
    sha.copy_from_slice(&d);
    Ok((crc.finalize(), size, sha))
}

/// AXML 改名：包名前缀批量替换 + versionName + versionCode。
fn patch_manifest(plain: &[u8], id: &Identity) -> Result<Vec<u8>> {
    let old_pkg = id.old_package.clone();
    let new_pkg = id.new_package.clone();
    let old_vn = id.old_version_name.clone();
    let new_vn = id.new_version_name.clone();
    let mut axml = crate::pool::rewrite_pool(plain, |s| {
        if s == old_pkg {
            return Some(new_pkg.clone());
        }
        if let Some(rest) = s.strip_prefix(&format!("{old_pkg}.")) {
            return Some(format!("{new_pkg}.{rest}"));
        }
        if let (Some(o), Some(n)) = (&old_vn, &new_vn) {
            if s == o {
                return Some(n.clone());
            }
        }
        None
    })?;
    if id.new_version_code != 0 {
        crate::axml::set_version_code(&mut axml, id.new_version_code)?;
    }
    Ok(axml)
}

/// arsc 改名：全局字符串池里的应用名 + package chunk 头部的定长包名字段。
fn patch_arsc(plain: &[u8], id: &Identity) -> Result<Vec<u8>> {
    let old = id.old_labels.clone();
    let new_label = id.new_label.clone();
    let mut arsc = crate::pool::rewrite_pool(plain, |s| {
        if let (Some(n), true) = (&new_label, old.iter().any(|o| o == s)) {
            return Some(n.clone());
        }
        None
    })?;
    if !id.new_package.is_empty() {
        crate::arsc::set_package_name(&mut arsc, &id.new_package)?;
    }
    Ok(arsc)
}

// ---------------------------------------------------------------- 写出

/// 一段要放进 APK Signing Block 的 (id, value)。
pub type SignBlock = (u32, Vec<u8>);

/// 由上层（`ep-sign`）实现：拿「内容摘要」产出签名块。
pub trait BlockSigner {
    fn make_blocks(&self, content_digest: &[u8]) -> Result<Vec<SignBlock>>;
}

/// 把签名块按规范包成 `APK Signing Block` 字节。
pub fn assemble_signing_block(blocks: &[SignBlock]) -> Vec<u8> {
    let mut body = Vec::new();
    for (id, value) in blocks {
        body.extend_from_slice(&((4 + value.len()) as u64).to_le_bytes());
        body.extend_from_slice(&id.to_le_bytes());
        body.extend_from_slice(value);
    }
    let total = body.len() as u64 + 8 + 16;
    let mut out = Vec::with_capacity(total as usize);
    out.extend_from_slice(&total.to_le_bytes());
    out.extend_from_slice(&body);
    out.extend_from_slice(&total.to_le_bytes());
    out.extend_from_slice(b"APK Sig Block 42");
    out
}

/// 完整写出：条目区 → 签名块 → 中央目录 → EOCD。
pub fn write_apk<W: Write>(
    plan: &Plan,
    signer: Option<&dyn BlockSigner>,
    out: W,
) -> Result<u64> {
    let mut w = ZipWriter::new(out);
    for e in &plan.entries {
        let meta = EntryMeta {
            name: &e.name,
            compress: e.compress,
            align: e.align,
            crc32: e.crc32,
            uncompressed_size: e.uncompressed_size,
            compressed_size: e.compressed_size,
            mod_time: e.mod_time,
            mod_date: e.mod_date,
            external_attr: e.external_attr,
            extra: &e.extra,
        };
        match &e.payload {
            Payload::Bytes(b) => {
                w.add_bytes(&meta, b)?;
            }
            Payload::File(path) => {
                w.add_with(&meta, |feed: &mut Feed<'_, W>| {
                    let mut f = std::fs::File::open(path)?;
                    let mut buf = vec![0u8; 1 << 20];
                    loop {
                        let n = f.read(&mut buf)?;
                        if n == 0 {
                            break;
                        }
                        feed.write_all(&buf[..n])?;
                    }
                    Ok(())
                })?;
            }
        }
    }

    let data_end = w.data_end();
    let cd = w.central_directory().to_vec();
    let count = w.count();
    let (mut out, mut digest) = w.finish_data()?;

    let eocd_for_digest = zip::eocd_bytes(count, cd.len() as u64, data_end, &plan.comment);
    digest.update(&cd);
    digest.end_segment();
    digest.update(&eocd_for_digest);
    digest.end_segment();
    let content_digest = digest.digest();

    let blocks = match signer {
        Some(s) => s.make_blocks(&content_digest)?,
        None => Vec::new(),
    };
    let block = if blocks.is_empty() {
        Vec::new()
    } else {
        assemble_signing_block(&blocks)
    };
    out.write_all(&block)?;
    let cd_offset = data_end + block.len() as u64;
    out.write_all(&cd)?;
    let eocd = zip::eocd_bytes(count, cd.len() as u64, cd_offset, &plan.comment);
    out.write_all(&eocd)?;
    out.flush()?;
    Ok(cd_offset + cd.len() as u64 + eocd.len() as u64)
}
