//! `ResStringPool`（AXML 与 resources.arsc 共用同一套字符串池）的解析与重写。
//!
//! 为什么需要重写而不是原地改字节：池里每个字符串是长度前缀的，改短了后面全部偏移都要动。
//! 好消息是池是**自包含的一个 chunk**，把它整段重建、把文件头里的总长度改掉即可，
//! 后续 chunk 是顺序遍历的，没有绝对偏移指向池内部。

use crate::error::{format_err, ApkError, Result};

pub const RES_STRING_POOL_TYPE: u16 = 0x0001;
pub const RES_TABLE_TYPE: u16 = 0x0002;
pub const RES_XML_TYPE: u16 = 0x0003;

const FLAG_SORTED: u32 = 0x0000_0001;
const FLAG_UTF8: u32 = 0x0000_0100;

#[derive(Debug, Clone)]
pub struct StringPool {
    pub utf8: bool,
    pub sorted: bool,
    pub strings: Vec<String>,
    /// 样式表（AXML 基本不用，但必须原样搬回去）。
    style_offsets: Vec<u32>,
    style_data: Vec<u8>,
}

fn u16_at(b: &[u8], off: usize) -> Result<u16> {
    b.get(off..off + 2)
        .map(|s| u16::from_le_bytes([s[0], s[1]]))
        .ok_or_else(|| ApkError::Format(format!("字符串池越界读 @ {off}")))
}

fn u32_at(b: &[u8], off: usize) -> Result<u32> {
    b.get(off..off + 4)
        .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        .ok_or_else(|| ApkError::Format(format!("字符串池越界读 @ {off}")))
}

impl StringPool {
    /// `chunk` 必须正好从池 chunk 起点开始。
    pub fn parse(chunk: &[u8]) -> Result<StringPool> {
        if u16_at(chunk, 0)? != RES_STRING_POOL_TYPE {
            return format_err("不是字符串池 chunk");
        }
        let header_size = u16_at(chunk, 2)? as usize;
        let size = u32_at(chunk, 4)? as usize;
        let string_count = u32_at(chunk, 8)? as usize;
        let style_count = u32_at(chunk, 12)? as usize;
        let flags = u32_at(chunk, 16)?;
        let strings_start = u32_at(chunk, 20)? as usize;
        let styles_start = u32_at(chunk, 24)? as usize;
        if size > chunk.len() {
            return format_err("字符串池声明长度超出文件");
        }
        let utf8 = flags & FLAG_UTF8 != 0;
        let sorted = flags & FLAG_SORTED != 0;

        let mut strings = Vec::with_capacity(string_count);
        let mut p = strings_start;
        for _ in 0..string_count {
            let (s, np) = decode_string(chunk, p, utf8)?;
            strings.push(s);
            p = np;
        }

        let mut style_offsets = Vec::new();
        let mut style_data = Vec::new();
        if style_count > 0 && styles_start != 0 {
            for i in 0..style_count {
                style_offsets.push(u32_at(chunk, header_size + string_count * 4 + i * 4)?);
            }
            let end = size;
            if styles_start <= end && styles_start <= chunk.len() {
                style_data = chunk[styles_start..end.min(chunk.len())].to_vec();
            }
        }

        Ok(StringPool {
            utf8,
            sorted,
            strings,
            style_offsets,
            style_data,
        })
    }

    pub fn serialize(&self) -> Vec<u8> {
        let mut data = Vec::new();
        let mut offsets = Vec::with_capacity(self.strings.len());
        for s in &self.strings {
            offsets.push(data.len() as u32);
            if self.utf8 {
                encode_utf8_mutf(s, &mut data);
            } else {
                encode_utf16(s, &mut data);
            }
        }
        // 字符串区之后要 4 字节对齐（池整体也是）
        while data.len() % 4 != 0 {
            data.push(0);
        }

        let string_count = self.strings.len();
        let style_count = self.style_offsets.len();
        let header_size = 28usize;
        let strings_start = header_size + string_count * 4 + style_count * 4;
        let data_end = strings_start + data.len();
        let styles_start = if style_count > 0 { data_end } else { 0 };
        let total = (data_end + self.style_data.len() + 3) & !3usize;

        let mut out = Vec::with_capacity(total);
        out.extend_from_slice(&RES_STRING_POOL_TYPE.to_le_bytes());
        out.extend_from_slice(&(header_size as u16).to_le_bytes());
        out.extend_from_slice(&(total as u32).to_le_bytes());
        out.extend_from_slice(&(string_count as u32).to_le_bytes());
        out.extend_from_slice(&(style_count as u32).to_le_bytes());
        let mut flags = 0u32;
        if self.utf8 {
            flags |= FLAG_UTF8;
        }
        if self.sorted {
            flags |= FLAG_SORTED;
        }
        out.extend_from_slice(&flags.to_le_bytes());
        out.extend_from_slice(&(strings_start as u32).to_le_bytes());
        out.extend_from_slice(&(styles_start as u32).to_le_bytes());
        for o in &offsets {
            out.extend_from_slice(&o.to_le_bytes());
        }
        for o in &self.style_offsets {
            out.extend_from_slice(&o.to_le_bytes());
        }
        out.extend_from_slice(&data);
        if style_count > 0 {
            out.extend_from_slice(&self.style_data);
        }
        while out.len() < total {
            out.push(0);
        }
        out
    }
}

fn decode_utf16_len(b: &[u8], off: usize) -> Result<(usize, usize)> {
    let first = u16_at(b, off)?;
    if first & 0x8000 != 0 {
        let second = u16_at(b, off + 2)?;
        let len = (((first & 0x7fff) as usize) << 16) | second as usize;
        Ok((len, off + 4))
    } else {
        Ok((first as usize, off + 2))
    }
}

fn decode_utf8_len(b: &[u8], off: usize) -> Result<(usize, usize)> {
    let first = b
        .get(off)
        .copied()
        .ok_or_else(|| ApkError::Format("UTF-8 长度越界".into()))?;
    if first & 0x80 != 0 {
        let second = *b
            .get(off + 1)
            .ok_or_else(|| ApkError::Format("UTF-8 长度越界".into()))?;
        let len = (((first & 0x7f) as usize) << 8) | second as usize;
        Ok((len, off + 2))
    } else {
        Ok((first as usize, off + 1))
    }
}

fn decode_string(b: &[u8], off: usize, utf8: bool) -> Result<(String, usize)> {
    if utf8 {
        let (_utf16_len, p) = decode_utf8_len(b, off)?;
        let (byte_len, p) = decode_utf8_len(b, p)?;
        let bytes = b
            .get(p..p + byte_len)
            .ok_or_else(|| ApkError::Format("UTF-8 字符串越界".into()))?;
        let units = mutf8_to_utf16(bytes);
        Ok((String::from_utf16_lossy(&units), p + byte_len + 1))
    } else {
        let (len, p) = decode_utf16_len(b, off)?;
        let mut units = Vec::with_capacity(len);
        for i in 0..len {
            units.push(u16_at(b, p + i * 2)?);
        }
        Ok((String::from_utf16_lossy(&units), p + len * 2 + 2))
    }
}

/// MUTF-8：代理对按 CESU-8 各占 3 字节，U+0000 编码为 C0 80。
fn mutf8_to_utf16(b: &[u8]) -> Vec<u16> {
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0usize;
    while i < b.len() {
        let c = b[i];
        if c & 0x80 == 0 {
            out.push(c as u16);
            i += 1;
        } else if c & 0xe0 == 0xc0 {
            if i + 1 >= b.len() {
                break;
            }
            out.push((((c & 0x1f) as u16) << 6) | (b[i + 1] & 0x3f) as u16);
            i += 2;
        } else if c & 0xf0 == 0xe0 {
            if i + 2 >= b.len() {
                break;
            }
            out.push(
                (((c & 0x0f) as u16) << 12)
                    | (((b[i + 1] & 0x3f) as u16) << 6)
                    | (b[i + 2] & 0x3f) as u16,
            );
            i += 3;
        } else {
            // 4 字节序列（非 MUTF-8 但见过就按标准 UTF-8 解）
            if i + 3 >= b.len() {
                break;
            }
            let cp = (((c & 0x07) as u32) << 18)
                | (((b[i + 1] & 0x3f) as u32) << 12)
                | (((b[i + 2] & 0x3f) as u32) << 6)
                | (b[i + 3] & 0x3f) as u32;
            let cp = cp.min(0x10ffff);
            if (0xd800..0xdc00).contains(&cp) || (0xdc00..0xe000).contains(&cp) {
                out.push(cp as u16);
            } else {
                let v = cp - 0x10000;
                out.push(0xd800 + (v >> 10) as u16);
                out.push(0xdc00 + (v & 0x3ff) as u16);
            }
            i += 4;
        }
    }
    out
}

fn utf16_len_field(out: &mut Vec<u8>, len: usize) {
    if len > 0x7fff {
        let l = 0x8000u16 | ((len >> 16) as u16 & 0x7fff);
        out.extend_from_slice(&l.to_le_bytes());
        out.extend_from_slice(&((len & 0xffff) as u16).to_le_bytes());
    } else {
        out.extend_from_slice(&(len as u16).to_le_bytes());
    }
}

fn utf8_len_field(out: &mut Vec<u8>, len: usize) {
    if len > 0x7f {
        out.push(0x80 | ((len >> 8) as u8 & 0x7f));
        out.push((len & 0xff) as u8);
    } else {
        out.push(len as u8);
    }
}

fn encode_utf16(s: &str, out: &mut Vec<u8>) {
    let units: Vec<u16> = s.encode_utf16().collect();
    utf16_len_field(out, units.len());
    for u in &units {
        out.extend_from_slice(&u.to_le_bytes());
    }
    out.extend_from_slice(&[0, 0]);
}

fn encode_utf8_mutf(s: &str, out: &mut Vec<u8>) {
    let units: Vec<u16> = s.encode_utf16().collect();
    let mut bytes = Vec::with_capacity(s.len());
    for &u in &units {
        if (0x0001..=0x007f).contains(&u) {
            bytes.push(u as u8);
        } else if u <= 0x07ff {
            bytes.push(0xc0 | (u >> 6) as u8);
            bytes.push(0x80 | (u & 0x3f) as u8);
        } else {
            bytes.push(0xe0 | (u >> 12) as u8);
            bytes.push(0x80 | ((u >> 6) & 0x3f) as u8);
            bytes.push(0x80 | (u & 0x3f) as u8);
        }
    }
    // UTF-8 池的两个长度字段都是「UTF-8 风格变长整数」（1 或 2 字节），
    // 与 UTF-16 池的 u16 长度字段不是一回事 —— 这里写错会让整个池报废。
    utf8_len_field(out, units.len());
    utf8_len_field(out, bytes.len());
    out.extend_from_slice(&bytes);
    out.push(0);
}
/// 池 chunk 的起点与总长度。
pub fn pool_bounds(file: &[u8]) -> Result<(usize, usize)> {
    let ty = u16_at(file, 0)?;
    let pool_off = match ty {
        RES_XML_TYPE => 8usize,
        RES_TABLE_TYPE => 12usize,
        _ => return format_err(format!("未知容器类型 0x{ty:04x}")),
    };
    let size = u32_at(file, pool_off + 4)? as usize;
    Ok((pool_off, size))
}

/// 用 `map` 给出的替换规则重建文件里的字符串池；`map` 返回 `None` 表示原样保留。
/// 返回新文件字节（长度可能变化）。
pub fn rewrite_pool<F>(file: &[u8], map: F) -> Result<Vec<u8>>
where
    F: Fn(&str) -> Option<String>,
{
    let (pool_off, pool_size) = pool_bounds(file)?;
    let pool = StringPool::parse(
        file.get(pool_off..pool_off + pool_size)
            .ok_or_else(|| ApkError::Format("字符串池越界".into()))?,
    )?;
    let mut changed = false;
    let mut new_strings = Vec::with_capacity(pool.strings.len());
    for s in &pool.strings {
        match map(s) {
            Some(n) if n != *s => {
                changed = true;
                new_strings.push(n);
            }
            _ => new_strings.push(s.clone()),
        }
    }
    if !changed {
        return Ok(file.to_vec());
    }
    let mut pool2 = pool.clone();
    pool2.strings = new_strings;
    let pool_bytes = pool2.serialize();

    let header_size = u16_at(file, 2)? as usize;
    let total_old = u32_at(file, 4)? as usize;
    if total_old != file.len() {
        // 允许尾部有多余字节（罕见），只按声明长度处理。
    }
    let mut out = Vec::with_capacity(file.len() - pool_size + pool_bytes.len());
    out.extend_from_slice(&file[..pool_off]);
    out.extend_from_slice(&pool_bytes);
    let tail = pool_off + pool_size;
    if tail <= file.len() {
        out.extend_from_slice(&file[tail..]);
    }
    // 更新容器头的总长度（偏移 4，u32）
    let new_total = out.len() as u32;
    out[4..8].copy_from_slice(&new_total.to_le_bytes());
    let _ = header_size;
    Ok(out)
}
