//! 手写最小 DER 编码器：只够签发「自签名证书」与 PKCS#7 SignedData。
//!
//! 不引第三方 ASN.1 库的理由：这里要写的东西固定且极少（十来个 TLV），
//! 手写比对接一套通用 ASN.1 模型更不容易出错，也少一条供应链。

fn encode_len(len: usize, out: &mut Vec<u8>) {
    if len < 0x80 {
        out.push(len as u8);
    } else {
        let bytes = len.to_be_bytes();
        let first = bytes.iter().position(|&b| b != 0).unwrap_or(bytes.len() - 1);
        let n = bytes.len() - first;
        out.push(0x80 | n as u8);
        out.extend_from_slice(&bytes[first..]);
    }
}

pub fn tlv(tag: u8, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 6);
    out.push(tag);
    encode_len(body.len(), &mut out);
    out.extend_from_slice(body);
    out
}

pub fn seq(parts: &[Vec<u8>]) -> Vec<u8> {
    let mut body = Vec::new();
    for p in parts {
        body.extend_from_slice(p);
    }
    tlv(0x30, &body)
}

pub fn set(parts: &[Vec<u8>]) -> Vec<u8> {
    let mut body = Vec::new();
    for p in parts {
        body.extend_from_slice(p);
    }
    tlv(0x31, &body)
}

/// INTEGER（去掉前导 0，必要时补 0 以免被当成负数）。
pub fn int(bytes: &[u8]) -> Vec<u8> {
    let mut b = bytes;
    while b.len() > 1 && b[0] == 0 {
        b = &b[1..];
    }
    let mut body = Vec::with_capacity(b.len() + 1);
    if b[0] & 0x80 != 0 {
        body.push(0);
    }
    body.extend_from_slice(b);
    tlv(0x02, &body)
}

pub fn small_int(v: u32) -> Vec<u8> {
    int(&v.to_be_bytes())
}

pub fn oid(bytes: &[u8]) -> Vec<u8> {
    tlv(0x06, bytes)
}

pub fn null() -> Vec<u8> {
    tlv(0x05, &[])
}

pub fn utf8(s: &str) -> Vec<u8> {
    tlv(0x0c, s.as_bytes())
}

pub fn utctime(s: &str) -> Vec<u8> {
    tlv(0x17, s.as_bytes())
}

/// GeneralizedTime（年份 ≥ 2050 时必须用它，UTCTime 只装两位年）。
pub fn generalized_time(s: &str) -> Vec<u8> {
    tlv(0x18, s.as_bytes())
}

pub fn octet(s: &[u8]) -> Vec<u8> {
    tlv(0x04, s)
}

pub fn bit_string(s: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(s.len() + 1);
    body.push(0); // 未用位数 = 0
    body.extend_from_slice(s);
    tlv(0x03, &body)
}

/// [0] EXPLICIT 包装（证书 version 用）。
pub fn explicit0(inner: &[u8]) -> Vec<u8> {
    tlv(0xa0, inner)
}

// 常用 OID 的 DER 内容（不含 tag/len）
pub const OID_SHA256_WITH_RSA: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x0b];
pub const OID_CN: &[u8] = &[0x55, 0x04, 0x03];
pub const OID_PKCS7_SIGNED_DATA: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x07, 0x02];
pub const OID_PKCS7_DATA: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x07, 0x01];
pub const OID_SHA256: &[u8] = &[0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01];

pub fn alg_sha256_rsa() -> Vec<u8> {
    seq(&[oid(OID_SHA256_WITH_RSA), null()])
}
