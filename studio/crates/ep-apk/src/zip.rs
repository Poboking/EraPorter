//! 最小但正确的 ZIP 读写：只覆盖 APK 用得到的子集。
//!
//! 刻意不做的事：ZIP64、加密、多卷、写出 data descriptor（读入时容忍）。
//! 出现就明确报错，而不是悄悄产出坏包。

use crate::error::{format_err, invalid, ApkError, Result};
use std::io::{Read, Write};

pub const SIG_LOCAL: u32 = 0x0403_4b50;
pub const SIG_CENTRAL: u32 = 0x0201_4b50;
pub const SIG_EOCD: u32 = 0x0605_4b50;

const FLAG_ENCRYPTED: u16 = 0x0001;
const FLAG_UTF8_NAME: u16 = 0x0800;
const EXTRA_ALIGNMENT_ID: u16 = 0xd935;

fn at_u16(b: &[u8], off: usize) -> Result<u16> {
    b.get(off..off + 2)
        .map(|s| u16::from_le_bytes([s[0], s[1]]))
        .ok_or_else(|| ApkError::Format(format!("越界读 u16 @ {off}")))
}

fn at_u32(b: &[u8], off: usize) -> Result<u32> {
    b.get(off..off + 4)
        .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        .ok_or_else(|| ApkError::Format(format!("越界读 u32 @ {off}")))
}

#[derive(Debug, Clone)]
pub struct Entry {
    pub name: String,
    pub method: u16,
    pub crc32: u32,
    pub compressed_size: u64,
    pub uncompressed_size: u64,
    pub flags: u16,
    pub local_header_offset: u64,
    pub mod_time: u16,
    pub mod_date: u16,
    pub internal_attr: u16,
    pub external_attr: u32,
    /// 原始 extra（已剔掉 alignment 字段）。
    pub extra: Vec<u8>,
}

impl Entry {
    pub fn is_dir(&self) -> bool {
        self.name.ends_with('/')
    }

    pub fn is_stored(&self) -> bool {
        self.method == 0
    }
}

#[derive(Debug, Clone)]
pub struct Archive {
    pub entries: Vec<Entry>,
    pub comment: Vec<u8>,
    pub cd_offset: u64,
    pub cd_size: u64,
}

pub fn parse(data: &[u8]) -> Result<Archive> {
    let eocd = find_eocd(data)?;
    let count = at_u16(data, eocd + 10)? as u64;
    let cd_size = at_u32(data, eocd + 12)? as u64;
    let cd_offset = at_u32(data, eocd + 16)? as u64;
    let comment_len = at_u16(data, eocd + 20)? as usize;
    if count == 0xFFFF || cd_size == 0xFFFF_FFFF || cd_offset == 0xFFFF_FFFF {
        return format_err("不支持 ZIP64（APK 不应出现）");
    }
    let comment = data
        .get(eocd + 22..eocd + 22 + comment_len)
        .ok_or_else(|| ApkError::Format("EOCD 注释越界".into()))?
        .to_vec();

    let mut entries = Vec::with_capacity(count as usize);
    let mut p = cd_offset as usize;
    for i in 0..count {
        if at_u32(data, p)? != SIG_CENTRAL {
            return format_err(format!("中央目录第 {i} 条签名不符 @ {p}"));
        }
        let flags = at_u16(data, p + 8)?;
        let method = at_u16(data, p + 10)?;
        let mod_time = at_u16(data, p + 12)?;
        let mod_date = at_u16(data, p + 14)?;
        let crc32 = at_u32(data, p + 16)?;
        let csize = at_u32(data, p + 20)? as u64;
        let usize_ = at_u32(data, p + 24)? as u64;
        let name_len = at_u16(data, p + 28)? as usize;
        let extra_len = at_u16(data, p + 30)? as usize;
        let comment_len_c = at_u16(data, p + 32)? as usize;
        let internal_attr = at_u16(data, p + 36)?;
        let external_attr = at_u32(data, p + 38)?;
        let local_header_offset = at_u32(data, p + 42)? as u64;
        let name_off = p + 46;
        let name = String::from_utf8_lossy(
            data.get(name_off..name_off + name_len)
                .ok_or_else(|| ApkError::Format("条目名越界".into()))?,
        )
        .into_owned();
        let extra_off = name_off + name_len;
        let extra_raw = data
            .get(extra_off..extra_off + extra_len)
            .ok_or_else(|| ApkError::Format("中央目录 extra 越界".into()))?;
        let extra = strip_alignment_field(extra_raw);

        if flags & FLAG_ENCRYPTED != 0 {
            return invalid(format!("条目 {name} 被加密，APK 不支持"));
        }

        entries.push(Entry {
            name,
            method,
            crc32,
            compressed_size: csize,
            uncompressed_size: usize_,
            flags,
            local_header_offset,
            mod_time,
            mod_date,
            internal_attr,
            external_attr,
            extra,
        });
        p += 46 + name_len + extra_len + comment_len_c;
    }

    Ok(Archive {
        entries,
        comment,
        cd_offset,
        cd_size,
    })
}

pub fn strip_alignment_field(extra: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(extra.len());
    let mut p = 0usize;
    while p + 4 <= extra.len() {
        let id = u16::from_le_bytes([extra[p], extra[p + 1]]);
        let sz = u16::from_le_bytes([extra[p + 2], extra[p + 3]]) as usize;
        let end = p + 4 + sz;
        if end > extra.len() {
            break;
        }
        if id != EXTRA_ALIGNMENT_ID {
            out.extend_from_slice(&extra[p..end]);
        }
        p = end;
    }
    out
}

fn find_eocd(data: &[u8]) -> Result<usize> {
    let len = data.len();
    if len < 22 {
        return format_err("文件太短，不是 zip");
    }
    let min = len.saturating_sub(22 + 0xFFFF);
    let mut p = len - 22;
    loop {
        if at_u32(data, p)? == SIG_EOCD {
            let comment_len = at_u16(data, p + 20)? as usize;
            if p + 22 + comment_len == len {
                return Ok(p);
            }
        }
        if p == min {
            break;
        }
        p -= 1;
    }
    format_err("找不到 EOCD（不是 zip / 被截断）")
}

impl Archive {
    pub fn raw_data<'a>(&self, data: &'a [u8], e: &Entry) -> Result<&'a [u8]> {
        let off = e.local_header_offset as usize;
        if at_u32(data, off)? != SIG_LOCAL {
            return format_err(format!("条目 {} 本地头签名不符", e.name));
        }
        let name_len = at_u16(data, off + 26)? as usize;
        let extra_len = at_u16(data, off + 28)? as usize;
        let start = off + 30 + name_len + extra_len;
        let end = start + e.compressed_size as usize;
        data.get(start..end)
            .ok_or_else(|| ApkError::Format(format!("条目 {} 数据越界", e.name)))
    }

    pub fn data_of(&self, data: &[u8], e: &Entry) -> Result<Vec<u8>> {
        let raw = self.raw_data(data, e)?;
        match e.method {
            0 => Ok(raw.to_vec()),
            8 => {
                let mut out = Vec::with_capacity(e.uncompressed_size as usize);
                let mut d = flate2::read::DeflateDecoder::new(raw);
                d.read_to_end(&mut out)
                    .map_err(|err| ApkError::Format(format!("条目 {} 解压失败：{err}", e.name)))?;
                Ok(out)
            }
            m => format_err(format!("条目 {} 用了不支持的压缩方法 {m}", e.name)),
        }
    }

    pub fn find(&self, name: &str) -> Option<&Entry> {
        self.entries.iter().find(|e| e.name == name)
    }
}

// ---------------------------------------------------------------- 内容摘要

/// APK 签名用的「内容摘要」。
///
/// 口径（照 AOSP `ApkSigningBlockUtils.computeOneMbChunkContentDigests`）：
/// 三个段（条目区 / 中央目录 / EOCD（CD 偏移改成签名块起点））各自按 1 MiB 切块，
/// 每块算 `SHA-256(0xa5 || u32le 块长 || 块内容)`，最后把**三段所有块的摘要按顺序拼起来**，
/// 再算一次 `SHA-256(0x5a || u32le 总块数 || 全部块摘要)`。
///
/// 注意：最终摘要里有一个「总块数」字段，漏掉它得到的值与 apksigner 对不上。
pub struct ContentDigest {
    chunks: Vec<Vec<u8>>,
    buf: Vec<u8>,
}

impl Default for ContentDigest {
    fn default() -> Self {
        Self::new()
    }
}

impl ContentDigest {
    pub fn new() -> Self {
        Self {
            chunks: Vec::new(),
            buf: Vec::with_capacity(1 << 20),
        }
    }

    pub fn update(&mut self, mut data: &[u8]) {
        while !data.is_empty() {
            let room = (1usize << 20) - self.buf.len();
            let take = room.min(data.len());
            self.buf.extend_from_slice(&data[..take]);
            data = &data[take..];
            if self.buf.len() == (1usize << 20) {
                self.flush_chunk();
            }
        }
    }

    /// 结束一个段：把不足 1 MiB 的尾巴单独成块（空段不产块）。
    pub fn end_segment(&mut self) {
        if !self.buf.is_empty() {
            self.flush_chunk();
        }
    }

    fn flush_chunk(&mut self) {
        use sha2::{Digest, Sha256};
        let mut h = Sha256::new();
        h.update([0xa5u8]);
        h.update((self.buf.len() as u32).to_le_bytes());
        h.update(&self.buf);
        self.chunks.push(h.finalize().to_vec());
        self.buf.clear();
    }

    pub fn digest(self) -> Vec<u8> {
        use sha2::{Digest, Sha256};
        let mut h = Sha256::new();
        h.update([0x5au8]);
        h.update((self.chunks.len() as u32).to_le_bytes());
        for c in &self.chunks {
            h.update(c);
        }
        h.finalize().to_vec()
    }
}

/// 单段内容的摘要（便捷入口，测试与自检用）。
pub fn chunked_digest(data: &[u8]) -> Vec<u8> {
    let mut h = ContentDigest::new();
    h.update(data);
    h.end_segment();
    h.digest()
}

// ---------------------------------------------------------------- 写出

/// 一条待写入条目的元数据。
pub struct EntryMeta<'a> {
    pub name: &'a str,
    pub compress: bool,
    pub align: Option<u32>,
    pub crc32: u32,
    pub uncompressed_size: u64,
    pub compressed_size: u64,
    pub mod_time: u16,
    pub mod_date: u16,
    pub external_attr: u32,
    pub extra: &'a [u8],
}

/// 顺序写出 zip（数据区），边写边算第 1 段摘要。
pub struct ZipWriter<W: Write> {
    out: W,
    pos: u64,
    cd: Vec<u8>,
    count: u64,
    hasher: ContentDigest,
    /// 每条 (名字, 数据区偏移, 压缩方法)。
    pub placements: Vec<(String, u64, u16)>,
}

/// 把「写出去的字节」同时计入位置与内容摘要。
pub struct Feed<'a, W: Write> {
    out: &'a mut W,
    hasher: &'a mut ContentDigest,
    pos: &'a mut u64,
}

impl<W: Write> Write for Feed<'_, W> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.out.write_all(buf)?;
        *self.pos += buf.len() as u64;
        self.hasher.update(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.out.flush()
    }
}

impl<W: Write> ZipWriter<W> {
    pub fn new(out: W) -> Self {
        Self {
            out,
            pos: 0,
            cd: Vec::new(),
            count: 0,
            hasher: ContentDigest::new(),
            placements: Vec::new(),
        }
    }

    /// 写一条条目；`body` 负责把「数据区字节」写进 `Feed`。
    ///
    /// 长度与 CRC 必须由调用方先算好（STORED 大文件因此走「先扫一遍算 CRC，再流式复制」）。
    pub fn add_with<F>(&mut self, m: &EntryMeta<'_>, body: F) -> Result<u64>
    where
        F: FnOnce(&mut Feed<'_, W>) -> Result<()>,
    {
        let name = m.name.as_bytes();
        if name.len() > 0xFFFF {
            return invalid(format!("条目名过长：{}", m.name));
        }
        let align = if m.compress { None } else { m.align };
        let extra = build_extra(m.extra, align, self.pos + 30 + name.len() as u64)?;

        let method: u16 = if m.compress { 8 } else { 0 };
        let version_needed: u16 = if m.compress { 20 } else { 10 };
        let flags = FLAG_UTF8_NAME;
        if m.crc32.checked_add(0).is_none() || m.uncompressed_size > u32::MAX as u64 {
            return invalid(format!("条目过大（>4 GiB）：{}", m.name));
        }

        let mut hdr = Vec::with_capacity(30 + name.len() + extra.len());
        hdr.extend_from_slice(&SIG_LOCAL.to_le_bytes());
        hdr.extend_from_slice(&version_needed.to_le_bytes());
        hdr.extend_from_slice(&flags.to_le_bytes());
        hdr.extend_from_slice(&method.to_le_bytes());
        hdr.extend_from_slice(&m.mod_time.to_le_bytes());
        hdr.extend_from_slice(&m.mod_date.to_le_bytes());
        hdr.extend_from_slice(&m.crc32.to_le_bytes());
        hdr.extend_from_slice(&(m.compressed_size as u32).to_le_bytes());
        hdr.extend_from_slice(&(m.uncompressed_size as u32).to_le_bytes());
        hdr.extend_from_slice(&(name.len() as u16).to_le_bytes());
        hdr.extend_from_slice(&(extra.len() as u16).to_le_bytes());
        hdr.extend_from_slice(name);
        hdr.extend_from_slice(&extra);

        let hdr_off = self.pos;
        let data_off = hdr_off + hdr.len() as u64;
        if let Some(a) = align {
            if data_off % a as u64 != 0 {
                return format_err(format!(
                    "内部错误：{} 未对齐（{data_off} 不是 {a} 的倍数）",
                    m.name
                ));
            }
        }
        {
            let mut feed = Feed {
                out: &mut self.out,
                hasher: &mut self.hasher,
                pos: &mut self.pos,
            };
            feed.write_all(&hdr)?;
            body(&mut feed)?;
        }
        let written = self.pos - data_off;
        if written != m.compressed_size {
            return format_err(format!(
                "内部错误：{} 数据长度不符（写 {}，声明 {}）",
                m.name, written, m.compressed_size
            ));
        }

        let mut rec = Vec::with_capacity(46 + name.len() + extra.len());
        rec.extend_from_slice(&SIG_CENTRAL.to_le_bytes());
        rec.extend_from_slice(&0x0314u16.to_le_bytes()); // made by: unix, 2.0
        rec.extend_from_slice(&version_needed.to_le_bytes());
        rec.extend_from_slice(&flags.to_le_bytes());
        rec.extend_from_slice(&method.to_le_bytes());
        rec.extend_from_slice(&m.mod_time.to_le_bytes());
        rec.extend_from_slice(&m.mod_date.to_le_bytes());
        rec.extend_from_slice(&m.crc32.to_le_bytes());
        rec.extend_from_slice(&(m.compressed_size as u32).to_le_bytes());
        rec.extend_from_slice(&(m.uncompressed_size as u32).to_le_bytes());
        rec.extend_from_slice(&(name.len() as u16).to_le_bytes());
        rec.extend_from_slice(&(extra.len() as u16).to_le_bytes());
        rec.extend_from_slice(&0u16.to_le_bytes());
        rec.extend_from_slice(&0u16.to_le_bytes());
        rec.extend_from_slice(&0u16.to_le_bytes());
        rec.extend_from_slice(&m.external_attr.to_le_bytes());
        rec.extend_from_slice(&(hdr_off as u32).to_le_bytes());
        rec.extend_from_slice(name);
        rec.extend_from_slice(&extra);
        self.cd.extend_from_slice(&rec);

        self.count += 1;
        self.placements.push((m.name.to_string(), data_off, method));
        Ok(data_off)
    }

    /// 便捷版：payload 已在内存。
    pub fn add_bytes(&mut self, m: &EntryMeta<'_>, payload: &[u8]) -> Result<u64> {
        let expected = m.compressed_size as usize;
        if payload.len() != expected {
            return format_err(format!(
                "内部错误：{} payload 长度 {} != {}",
                m.name,
                payload.len(),
                expected
            ));
        }
        self.add_with(m, |feed| {
            feed.write_all(payload)?;
            Ok(())
        })
    }

    pub fn data_end(&self) -> u64 {
        self.pos
    }

    pub fn central_directory(&self) -> &[u8] {
        &self.cd
    }

    pub fn count(&self) -> u64 {
        self.count
    }

    /// 收尾条目区：返回 (writer, 第 1 段的内容摘要状态)。
    pub fn finish_data(mut self) -> Result<(W, ContentDigest)> {
        self.hasher.end_segment();
        Ok((self.out, self.hasher))
    }
}

fn build_extra(original: &[u8], align: Option<u32>, offset_before_extra: u64) -> Result<Vec<u8>> {
    let mut out = original.to_vec();
    let Some(a) = align else {
        return Ok(out);
    };
    if !a.is_power_of_two() || a < 2 {
        return invalid(format!("对齐值必须是 2 的幂：{a}"));
    }
    let cur = offset_before_extra + out.len() as u64;
    let d = ((a as u64 - (cur % a as u64)) % a as u64) as usize;
    let pad_total = match d {
        0 => 0,
        n if n >= 4 => n,
        n => n + a as usize,
    };
    if pad_total > 0 {
        if pad_total > 0xFFFF {
            return invalid("对齐填充过大");
        }
        out.extend_from_slice(&EXTRA_ALIGNMENT_ID.to_le_bytes());
        out.extend_from_slice(&((pad_total - 4) as u16).to_le_bytes());
        out.extend(std::iter::repeat(0u8).take(pad_total - 4));
    }
    Ok(out)
}

pub fn eocd_bytes(count: u64, cd_size: u64, cd_offset: u64, comment: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(22 + comment.len());
    out.extend_from_slice(&SIG_EOCD.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(count as u16).to_le_bytes());
    out.extend_from_slice(&(count as u16).to_le_bytes());
    out.extend_from_slice(&(cd_size as u32).to_le_bytes());
    out.extend_from_slice(&(cd_offset as u32).to_le_bytes());
    out.extend_from_slice(&(comment.len() as u16).to_le_bytes());
    out.extend_from_slice(comment);
    out
}

/// 统计 needle 在 hay 里出现的所有偏移。
pub fn find_all(hay: &[u8], needle: &[u8]) -> Vec<usize> {
    let mut out = Vec::new();
    if needle.is_empty() || hay.len() < needle.len() {
        return out;
    }
    let mut i = 0usize;
    while i + needle.len() <= hay.len() {
        match hay[i..].windows(needle.len()).position(|w| w == needle) {
            Some(rel) => {
                let at = i + rel;
                out.push(at);
                i = at + 1;
            }
            None => break,
        }
    }
    out
}

pub fn read_u16(b: &[u8], off: usize) -> Result<u16> {
    at_u16(b, off)
}

pub fn read_u32(b: &[u8], off: usize) -> Result<u32> {
    at_u32(b, off)
}
