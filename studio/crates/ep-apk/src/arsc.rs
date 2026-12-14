//! `resources.arsc` 里只动一处：package chunk 头部的 `name[128]`（UTF-16，NUL 结尾）。
//!
//! 它在 arsc 里是**定长字段**，所以改名就是写新值 + 补 0，不涉及任何偏移变化。
//! 其余（资源表、字符串池）见 `pool.rs`：标签文字走全局字符串池重建。

use crate::error::{format_err, ApkError, Result};
use crate::pool::{pool_bounds, StringPool, RES_TABLE_TYPE};

pub const RES_TABLE_PACKAGE_TYPE: u16 = 0x0200;
pub const RES_TABLE_TYPE_TYPE: u16 = 0x0201;
/// `char16_t[128]`。
const PACKAGE_NAME_UNITS: usize = 128;
/// `Res_value.dataType` 里表示「全局字符串池下标」的那一档。
const TYPE_STRING: u8 = 0x03;

fn u16_at(b: &[u8], off: usize) -> Result<u16> {
    b.get(off..off + 2)
        .map(|s| u16::from_le_bytes([s[0], s[1]]))
        .ok_or_else(|| ApkError::Format(format!("arsc 越界读 u16 @ {off}")))
}

fn u32_at(b: &[u8], off: usize) -> Result<u32> {
    b.get(off..off + 4)
        .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        .ok_or_else(|| ApkError::Format(format!("arsc 越界读 u32 @ {off}")))
}

/// 返回 package chunk 的起点。
pub fn find_package_chunk(arsc: &[u8]) -> Result<usize> {
    if u16_at(arsc, 0)? != RES_TABLE_TYPE {
        return format_err("不是 resources.arsc");
    }
    let (pool_off, pool_size) = pool_bounds(arsc)?;
    let mut p = pool_off + pool_size;
    while p + 8 <= arsc.len() {
        let ty = u16_at(arsc, p)?;
        let sz = u32_at(arsc, p + 4)? as usize;
        if sz < 8 || p + sz > arsc.len() {
            break;
        }
        if ty == RES_TABLE_PACKAGE_TYPE {
            return Ok(p);
        }
        p += sz;
    }
    format_err("arsc 里找不到 package chunk")
}

fn name_field_offset(arsc: &[u8]) -> Result<usize> {
    let pkg = find_package_chunk(arsc)?;
    let hsz = u16_at(arsc, pkg + 2)? as usize;
    if hsz < 12 + PACKAGE_NAME_UNITS * 2 {
        return format_err("package chunk 头部过短，无法定位 name 字段");
    }
    Ok(pkg + 12)
}

pub fn get_package_name(arsc: &[u8]) -> Result<String> {
    let off = name_field_offset(arsc)?;
    let mut units = Vec::new();
    for i in 0..PACKAGE_NAME_UNITS {
        let u = u16_at(arsc, off + i * 2)?;
        if u == 0 {
            break;
        }
        units.push(u);
    }
    Ok(String::from_utf16_lossy(&units))
}

/// 改 package 名（≤ 127 个 UTF-16 单元），剩余部分补 0。
pub fn set_package_name(arsc: &mut [u8], name: &str) -> Result<()> {
    let off = name_field_offset(arsc)?;
    let units: Vec<u16> = name.encode_utf16().collect();
    if units.len() >= PACKAGE_NAME_UNITS {
        return format_err(format!(
            "包名过长：{} 个 UTF-16 单元（上限 {}）",
            units.len(),
            PACKAGE_NAME_UNITS - 1
        ));
    }
    for i in 0..PACKAGE_NAME_UNITS {
        let v = units.get(i).copied().unwrap_or(0);
        arsc[off + i * 2..off + i * 2 + 2].copy_from_slice(&v.to_le_bytes());
    }
    Ok(())
}

/// 取某个资源 ID 在所有配置下解析到的字符串值（多语言应用名会有多条）。
pub fn string_values(arsc: &[u8], res_id: u32) -> Result<Vec<String>> {
    let want_type = ((res_id >> 16) & 0xff) as u8;
    let want_entry = (res_id & 0xffff) as usize;
    let (pool_off, pool_size) = pool_bounds(arsc)?;
    let pool = StringPool::parse(&arsc[pool_off..pool_off + pool_size])?;

    let pkg = find_package_chunk(arsc)?;
    let pkg_hsz = u16_at(arsc, pkg + 2)? as usize;
    let pkg_size = u32_at(arsc, pkg + 4)? as usize;
    let type_id_offset = if pkg_hsz >= 288 {
        u32_at(arsc, pkg + 284)? as u8
    } else {
        0
    };

    let mut out = Vec::new();
    let end = (pkg + pkg_size).min(arsc.len());
    let mut p = pkg + pkg_hsz;
    while p + 8 <= end {
        let ty = u16_at(arsc, p)?;
        let hsz = u16_at(arsc, p + 2)? as usize;
        let sz = u32_at(arsc, p + 4)? as usize;
        if sz < 8 || p + sz > arsc.len() {
            break;
        }
        if ty == RES_TABLE_TYPE_TYPE && hsz >= 20 {
            let chunk_type = arsc[p + 8];
            let flags = arsc[p + 9];
            if chunk_type.wrapping_add(type_id_offset) == want_type {
                let entry_count = u32_at(arsc, p + 12)? as usize;
                let entries_start = u32_at(arsc, p + 16)? as usize;
                let sparse = flags & 0x01 != 0;
                let offset16 = flags & 0x02 != 0;
                let mut entry_off: Option<usize> = None;
                if sparse {
                    for i in 0..entry_count {
                        let base = p + hsz + i * 4;
                        if base + 4 > arsc.len() {
                            break;
                        }
                        let idx = u16_at(arsc, base)? as usize;
                        if idx == want_entry {
                            entry_off = Some(u16_at(arsc, base + 2)? as usize * 4);
                            break;
                        }
                    }
                } else if want_entry < entry_count {
                    if offset16 {
                        let v = u16_at(arsc, p + hsz + want_entry * 2)? as usize;
                        if v != 0xffff {
                            entry_off = Some(v * 4);
                        }
                    } else {
                        let v = u32_at(arsc, p + hsz + want_entry * 4)? as usize;
                        if v != 0xffff_ffff {
                            entry_off = Some(v);
                        }
                    }
                }
                if let Some(eo) = entry_off {
                    let e = p + entries_start + eo;
                    if e + 8 <= arsc.len() {
                        let esz = u16_at(arsc, e)? as usize;
                        let eflags = u16_at(arsc, e + 2)?;
                        // FLAG_COMPLEX=0x0001：bag 型资源（样式/数组），不是字符串。
                        if eflags & 0x0001 == 0 {
                            let v = e + esz;
                            if v + 8 <= arsc.len() && arsc[v + 3] == TYPE_STRING {
                                let idx = u32_at(arsc, v + 4)? as usize;
                                if let Some(s) = pool.strings.get(idx) {
                                    out.push(s.clone());
                                }
                            }
                        }
                    }
                }
            }
        }
        p += sz;
    }
    out.sort();
    out.dedup();
    Ok(out)
}
