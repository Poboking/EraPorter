//! APK Signature Scheme v1（JAR 签名）。
//!
//! 为什么还要做：minSdk = 21。Android 5/6（API 21~23）只认 v1，
//! v2 是 24 才引入的。只出 v2/v3 等于把老机器全丢掉。

use crate::der;
use crate::error::{SignError, SignResult};
use crate::key::KeyMaterial;
use base64::Engine;
use sha2::{Digest, Sha256};

/// MANIFEST.MF / CERT.SF 的行宽上限（含 CRLF 共 72 字节，正文最多 70）。
const LINE_MAX: usize = 70;

fn b64(d: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(d)
}

fn sha256(d: &[u8]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(d);
    let out = h.finalize();
    let mut r = [0u8; 32];
    r.copy_from_slice(&out);
    r
}

/// 按 JAR 规范折行（续行以单个空格开头）。
fn push_line(out: &mut Vec<u8>, line: &str) {
    let bytes = line.as_bytes();
    let mut start = 0usize;
    let mut first = true;
    while start < bytes.len() {
        let room = if first { LINE_MAX } else { LINE_MAX - 1 };
        let end = (start + room).min(bytes.len());
        if !first {
            out.push(b' ');
        }
        out.extend_from_slice(&bytes[start..end]);
        out.extend_from_slice(b"\r\n");
        start = end;
        first = false;
    }
    if bytes.is_empty() {
        out.extend_from_slice(b"\r\n");
    }
}

pub struct V1Files {
    pub manifest: Vec<u8>,
    pub sf: Vec<u8>,
    pub rsa: Vec<u8>,
}

/// 生成 v1 的三件（内容摘要来自各条目的**未压缩**数据）。
pub fn build_v1(
    entries: &[(String, [u8; 32])],
    key: &KeyMaterial,
    signed_v2_v3: bool,
) -> SignResult<V1Files> {
    // ---- MANIFEST.MF
    let mut manifest = Vec::new();
    push_line(&mut manifest, "Manifest-Version: 1.0");
    push_line(&mut manifest, "Created-By: 1.0 (EraPorter)");
    manifest.extend_from_slice(b"\r\n");

    // 每条 section 的原始字节要单独留一份：CERT.SF 里的逐条摘要就是它。
    let mut sections: Vec<(String, Vec<u8>)> = Vec::new();
    for (name, digest) in entries {
        let mut sec = Vec::new();
        push_line(&mut sec, &format!("Name: {name}"));
        push_line(&mut sec, &format!("SHA-256-Digest: {}", b64(digest)));
        sec.extend_from_slice(b"\r\n");
        manifest.extend_from_slice(&sec);
        sections.push((name.clone(), sec));
    }

    // ---- CERT.SF
    let manifest_digest = sha256(&manifest);
    let mut sf = Vec::new();
    push_line(&mut sf, "Signature-Version: 1.0");
    push_line(&mut sf, "Created-By: 1.0 (EraPorter)");
    push_line(
        &mut sf,
        &format!("SHA-256-Digest-Manifest: {}", b64(&manifest_digest)),
    );
    if signed_v2_v3 {
        push_line(&mut sf, "X-Android-APK-Signed: 2, 3");
    }
    sf.extend_from_slice(b"\r\n");
    for (name, sec) in &sections {
        push_line(&mut sf, &format!("Name: {name}"));
        push_line(&mut sf, &format!("SHA-256-Digest: {}", b64(&sha256(sec))));
        sf.extend_from_slice(b"\r\n");
    }

    // ---- CERT.RSA（PKCS#7 SignedData，detached，签 CERT.SF 的字节）
    let rsa = pkcs7_signed_data(&sf, key)?;

    Ok(V1Files { manifest, sf, rsa })
}

fn pkcs7_signed_data(content: &[u8], key: &KeyMaterial) -> SignResult<Vec<u8>> {
    let sig = key.sign(content)?;
    let alg = der::alg_sha256_rsa();
    let digest_alg = der::seq(&[der::oid(der::OID_SHA256), der::null()]);

    // SignerInfo 的 issuerAndSerialNumber 必须与证书里的 issuer/serial 一致。
    let (issuer, serial) = issuer_and_serial(&key.cert_der)?;

    let signer_info = der::seq(&[
        der::small_int(1),
        der::seq(&[issuer, serial]),
        digest_alg,
        alg.clone(),
        der::octet(&sig),
    ]);

    let signed_data = der::seq(&[
        der::small_int(1),
        der::set(&[der::seq(&[der::oid(der::OID_SHA256), der::null()])]),
        der::seq(&[der::oid(der::OID_PKCS7_DATA)]),
        der::tlv(0xa0, &key.cert_der), // certificates [0] IMPLICIT
        der::set(&[signer_info]),
    ]);

    Ok(der::seq(&[
        der::oid(der::OID_PKCS7_SIGNED_DATA),
        der::tlv(0xa0, &signed_data),
    ]))
}

/// 从证书 DER 里挖出 issuer 的 DER 与 serial 的 DER（原样复制，不重编码）。
fn issuer_and_serial(cert: &[u8]) -> SignResult<(Vec<u8>, Vec<u8>)> {
    let (tag, cert_body) = read_tlv(cert, 0)?;
    if tag != 0x30 {
        return Err(SignError::Format("证书不是 SEQUENCE".into()));
    }
    let (_t, tbs) = read_tlv(cert_body, 0)?;
    let mut p = 0usize;
    // version [0] EXPLICIT 可能存在
    let (tag0, _body0, next0) = read_tlv_owned(tbs, p)?;
    if tag0 == 0xa0 {
        p = next0;
    }
    // serialNumber（整段 TLV，含 tag/len）
    let serial_start = p;
    let (_s, _sstart, send) = read_tlv_raw(tbs, p)?;
    let serial_der = tbs[serial_start..send].to_vec();
    p = send;
    // signature AlgorithmIdentifier
    let (_a, _as, aend) = read_tlv_raw(tbs, p)?;
    p = aend;
    // issuer Name（整段 TLV，含 SEQUENCE 头）
    let issuer_start = p;
    let (_i, _istart, iend) = read_tlv_raw(tbs, p)?;
    Ok((tbs[issuer_start..iend].to_vec(), serial_der))
}

/// 读一个 TLV，返回 (tag, 内容字节切片)。
fn read_tlv<'a>(b: &'a [u8], off: usize) -> SignResult<(u8, &'a [u8])> {
    let (tag, body, _) = read_tlv_owned(b, off)?;
    Ok((tag, body))
}

fn read_tlv_owned<'a>(b: &'a [u8], off: usize) -> SignResult<(u8, &'a [u8], usize)> {
    let (tag, start, end) = read_tlv_raw(b, off)?;
    Ok((tag, &b[start..end], end))
}

fn read_tlv_raw(b: &[u8], off: usize) -> SignResult<(u8, usize, usize)> {
    if off + 2 > b.len() {
        return Err(SignError::Format("证书 DER 截断".into()));
    }
    let tag = b[off];
    let l0 = b[off + 1];
    let (len, hdr) = if l0 < 0x80 {
        (l0 as usize, 2usize)
    } else {
        let n = (l0 & 0x7f) as usize;
        if n == 0 || off + 2 + n > b.len() {
            return Err(SignError::Format("证书 DER 长度异常".into()));
        }
        let mut v = 0usize;
        for i in 0..n {
            v = (v << 8) | b[off + 2 + i] as usize;
        }
        (v, 2 + n)
    };
    let start = off + hdr;
    let end = start + len;
    if end > b.len() {
        return Err(SignError::Format("证书 DER 越界".into()));
    }
    Ok((tag, start, end))
}
