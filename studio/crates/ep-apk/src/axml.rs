//! 二进制 AndroidManifest.xml（AXML）里按资源 ID 找属性、改属性值。
//!
//! 只需要两件事：把 `versionCode` 的 4 字节整数换掉、读出 `minSdkVersion`（v3 签名要用）。
//! 字符串相关的改名不在这里 —— 那走字符串池重建（见 `pool.rs`）。

use crate::error::{format_err, ApkError, Result};
use crate::pool::{pool_bounds, StringPool};

pub const RES_XML_START_ELEMENT: u16 = 0x0102;
pub const RES_XML_RESOURCE_MAP: u16 = 0x0180;

pub const ATTR_VERSION_CODE: u32 = 0x0101_021b;
pub const ATTR_VERSION_NAME: u32 = 0x0101_021c;
pub const ATTR_MIN_SDK: u32 = 0x0101_020c;
pub const ATTR_LABEL: u32 = 0x0101_0001;

const TYPE_INT_DEC: u8 = 0x10;

fn u16_at(b: &[u8], off: usize) -> Result<u16> {
    b.get(off..off + 2)
        .map(|s| u16::from_le_bytes([s[0], s[1]]))
        .ok_or_else(|| ApkError::Format(format!("AXML 越界读 u16 @ {off}")))
}

fn u32_at(b: &[u8], off: usize) -> Result<u32> {
    b.get(off..off + 4)
        .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        .ok_or_else(|| ApkError::Format(format!("AXML 越界读 u32 @ {off}")))
}

/// 遍历 XML 里的属性记录，返回 (typedValue 的 data 字段偏移, dataType)。
///
/// 属性资源 ID 来自 `RES_XML_RESOURCE_MAP` chunk：字符串池下标 → 框架属性 ID。
pub fn attr_offsets(axml: &[u8], want: u32) -> Result<Vec<(usize, u8)>> {
    let (pool_off, pool_size) = pool_bounds(axml)?;
    let mut p = pool_off + pool_size;
    let mut map: Vec<u32> = Vec::new();
    let mut found = Vec::new();

    while p + 8 <= axml.len() {
        let ty = u16_at(axml, p)?;
        let hsz = u16_at(axml, p + 2)? as usize;
        let sz = u32_at(axml, p + 4)? as usize;
        if sz < 8 || p + sz > axml.len() {
            break;
        }
        if ty == RES_XML_RESOURCE_MAP {
            let n = (sz - hsz) / 4;
            map.clear();
            for i in 0..n {
                map.push(u32_at(axml, p + hsz + i * 4)?);
            }
        } else if ty == RES_XML_START_ELEMENT {
            let ext = p + hsz;
            let attr_start = u16_at(axml, ext + 8)? as usize;
            let attr_size = u16_at(axml, ext + 10)? as usize;
            let attr_count = u16_at(axml, ext + 12)? as usize;
            if attr_size < 20 {
                return format_err("属性记录长度异常");
            }
            for i in 0..attr_count {
                let a = ext + attr_start + i * attr_size;
                if a + 20 > axml.len() {
                    break;
                }
                let name_idx = u32_at(axml, a + 4)? as usize;
                let Some(rid) = map.get(name_idx).copied() else {
                    continue;
                };
                if rid != want {
                    continue;
                }
                let data_type = *axml
                    .get(a + 15)
                    .ok_or_else(|| ApkError::Format("属性类型越界".into()))?;
                found.push((a + 16, data_type));
            }
        }
        p += sz;
    }
    Ok(found)
}

/// 把 `versionCode` 改成 `value`；必须恰好命中一处，否则报错（宁可失败也不出半成品）。
pub fn set_version_code(axml: &mut [u8], value: u32) -> Result<()> {
    let hits = attr_offsets(axml, ATTR_VERSION_CODE)?;
    if hits.len() != 1 {
        return format_err(format!(
            "manifest 里 versionCode 属性命中 {} 处（应为 1）",
            hits.len()
        ));
    }
    let (off, _) = hits[0];
    if off + 4 > axml.len() {
        return format_err("versionCode 数据偏移越界");
    }
    axml[off..off + 4].copy_from_slice(&value.to_le_bytes());
    axml[off - 1] = TYPE_INT_DEC;
    Ok(())
}

pub fn read_int_attr(axml: &[u8], res_id: u32, what: &str) -> Result<u32> {
    let hits = attr_offsets(axml, res_id)?;
    if hits.is_empty() {
        return format_err(format!("manifest 里找不到 {what}"));
    }
    let (off, _) = hits[0];
    u32_at(axml, off)
}

/// 读 `minSdkVersion`；缺省（没有 uses-sdk）按 1 处理，与平台一致。
pub fn read_min_sdk(axml: &[u8]) -> Result<u32> {
    match attr_offsets(axml, ATTR_MIN_SDK)? {
        v if v.is_empty() => Ok(1),
        v => u32_at(axml, v[0].0),
    }
}

/// 读一个引用型属性的 `data` 字段（如 `android:label="@0x7f0b0001"`）。
pub fn read_ref_attr(axml: &[u8], res_id: u32) -> Result<Option<u32>> {
    match attr_offsets(axml, res_id)? {
        v if v.is_empty() => Ok(None),
        v => Ok(Some(u32_at(axml, v[0].0)?)),
    }
}

/// 读 `package="..."` 属性（字符串池下标 → 值）。
pub fn read_package_name(axml: &[u8]) -> Result<String> {
    let (pool_off, pool_size) = pool_bounds(axml)?;
    let pool = StringPool::parse(&axml[pool_off..pool_off + pool_size])?;
    let mut p = pool_off + pool_size;
    while p + 8 <= axml.len() {
        let ty = u16_at(axml, p)?;
        let hsz = u16_at(axml, p + 2)? as usize;
        let sz = u32_at(axml, p + 4)? as usize;
        if sz < 8 || p + sz > axml.len() {
            break;
        }
        if ty == RES_XML_START_ELEMENT {
            let ext = p + hsz;
            let name_idx = u32_at(axml, ext + 4)? as usize;
            let is_root = pool
                .strings
                .get(name_idx)
                .map(|s| s == "manifest")
                .unwrap_or(false);
            if is_root {
                // package 属性没有命名空间、也没有资源 ID，用 `rawValue`/typedValue 的字符串下标。
                let attr_start = u16_at(axml, ext + 8)? as usize;
                let attr_size = u16_at(axml, ext + 10)? as usize;
                let attr_count = u16_at(axml, ext + 12)? as usize;
                for i in 0..attr_count {
                    let a = ext + attr_start + i * attr_size;
                    if a + 20 > axml.len() {
                        break;
                    }
                    let ns = u32_at(axml, a)?;
                    let nidx = u32_at(axml, a + 4)? as usize;
                    if ns != 0xFFFF_FFFF && ns != 0 {
                        continue;
                    }
                    let Some(nm) = pool.strings.get(nidx) else {
                        continue;
                    };
                    if nm != "package" {
                        continue;
                    }
                    let raw = u32_at(axml, a + 8)? as usize;
                    let data = u32_at(axml, a + 16)? as usize;
                    let idx = if raw != 0xFFFF_FFFF { raw } else { data };
                    if let Some(v) = pool.strings.get(idx) {
                        return Ok(v.clone());
                    }
                }
            }
        }
        p += sz;
    }
    format_err("manifest 里找不到 package 属性")
}
