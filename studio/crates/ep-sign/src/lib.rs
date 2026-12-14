//! APK 签名：v1（JAR）+ v2 + v3。
//!
//! 线格式严格照 AOSP `apksig` 的实现（`V2SchemeSigner` / `V3SchemeSigner` +
//! `ApkSigningBlockUtils.encodeAsSequenceOfLengthPrefixedElements`）：
//!
//! ```text
//! block_value = lp( lp(signer) + lp(signer) + ... )        // 双层长度前缀，没有 count
//! signer(v2)  = lp(signed_data) + lp(signatures) + lp(public_key)
//! signer(v3)  = lp(signed_data) + u32 minSdk + u32 maxSdk + lp(signatures) + lp(public_key)
//! signed_data(v2) = lp(digests) + lp(certs) + lp(attrs) + lp(empty)
//! signed_data(v3) = lp(digests) + lp(certs) + u32 minSdk + u32 maxSdk + lp(attrs)
//! digests     = 逐条 (u32 algId + lp(digest))
//! signatures  = 逐条 (u32 algId + lp(signature))
//! certs       = 逐条 lp(cert_der)
//! ```
//!
//! 注意：**没有元素计数**，全是「长度前缀的拼接」。这一点与很多二手资料不一致，
//! 写错会得到 `Malformed signer block`。

pub mod der;
pub mod error;
pub mod key;
pub mod v1;

use ep_apk::pack::{is_signature_entry, Plan, PlannedEntry, SignBlock};
use ep_apk::{write_apk, BlockSigner};
use error::{SignError, SignResult};
use sha2::Sha256;

pub use error::pem;
pub use key::KeyMaterial;

/// 签名算法 ID：RSASSA-PKCS1-v1_5 + SHA2-256。
const SIG_ALG_RSA_PKCS1_SHA256: u32 = 0x0103;
/// v2 防剥离属性 ID（apksig 的 STRIPPING_PROTECTION_ATTR_ID）。
const STRIPPING_PROTECTION_ATTR_ID: u32 = 0xbeef_f00d;
/// RSA-PKCS1-v1_5 + SHA2-256 在 APK Signature Scheme v3 里的最低支持 API。
const V3_MIN_SDK_FOR_SHA256: u32 = 24;
/// APK Signature Scheme v2 的块 ID。
pub const V2_BLOCK_ID: u32 = 0x7109_871a;
/// APK Signature Scheme v3 的块 ID。
pub const V3_BLOCK_ID: u32 = 0xf053_68c0;

#[derive(Debug, Clone)]
pub struct SignerOptions {
    pub v1: bool,
    pub v2: bool,
    pub v3: bool,
    pub min_sdk: u32,
    pub max_sdk: u32,
}

impl Default for SignerOptions {
    fn default() -> Self {
        Self {
            v1: true,
            v2: true,
            v3: true,
            min_sdk: 21,
            max_sdk: 0x7fff_ffff,
        }
    }
}

pub struct ApkSigner {
    pub key: KeyMaterial,
    pub opts: SignerOptions,
}

fn lp(b: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(4 + b.len());
    out.extend_from_slice(&(b.len() as u32).to_le_bytes());
    out.extend_from_slice(b);
    out
}

/// `encodeAsSequenceOfLengthPrefixedElements`：把每个元素长度前缀后直接拼接（无计数、无外层长度）。
fn cat_len_prefixed(items: &[Vec<u8>]) -> Vec<u8> {
    let mut out = Vec::with_capacity(items.iter().map(|i| 4 + i.len()).sum());
    for it in items {
        out.extend_from_slice(&(it.len() as u32).to_le_bytes());
        out.extend_from_slice(it);
    }
    out
}

/// `encodeAsSequenceOfLengthPrefixedPairsOfIntAndLengthPrefixedBytes`：
/// 每条记录 = `lp(u32 algId + lp(value))`，记录之间直接拼接（无计数）。
fn cat_pairs(items: &[(u32, Vec<u8>)]) -> Vec<u8> {
    let mut out = Vec::with_capacity(items.iter().map(|(_, v)| 12 + v.len()).sum());
    for (id, v) in items {
        let mut rec = Vec::with_capacity(8 + v.len());
        rec.extend_from_slice(&id.to_le_bytes());
        rec.extend_from_slice(&lp(v));
        out.extend_from_slice(&lp(&rec));
    }
    out
}

impl ApkSigner {
    pub fn new(key: KeyMaterial, opts: SignerOptions) -> Self {
        Self { key, opts }
    }

    /// v2 的防剥离属性：`[u32 8][u32 ATTR_ID][u32 3]`。
    fn stripping_protection_attr(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(12);
        out.extend_from_slice(&8u32.to_le_bytes());
        out.extend_from_slice(&STRIPPING_PROTECTION_ATTR_ID.to_le_bytes());
        out.extend_from_slice(&3u32.to_le_bytes());
        out
    }

    fn v2_signer(&self, digest: &[u8]) -> SignResult<Vec<u8>> {
        let digests = cat_pairs(&[(SIG_ALG_RSA_PKCS1_SHA256, digest.to_vec())]);
        let certs = cat_len_prefixed(&[self.key.cert_der.clone()]);
        // 同时出 v3 时要带上防剥离属性，否则会被判「v3 被剥掉」。
        let attrs = if self.opts.v3 {
            self.stripping_protection_attr()
        } else {
            Vec::new()
        };
        let signed_data = cat_len_prefixed(&[digests, certs, attrs, Vec::new()]);

        let sig = self.key.sign(&signed_data)?;
        let signatures = cat_pairs(&[(SIG_ALG_RSA_PKCS1_SHA256, sig)]);
        let public_key = self.key.public_key_der()?;

        let mut signer = Vec::with_capacity(12 + signed_data.len() + signatures.len() + public_key.len());
        signer.extend_from_slice(&lp(&signed_data));
        signer.extend_from_slice(&lp(&signatures));
        signer.extend_from_slice(&lp(&public_key));
        Ok(signer)
    }

    fn v3_signer(&self, digest: &[u8]) -> SignResult<Vec<u8>> {
        let digests = cat_pairs(&[(SIG_ALG_RSA_PKCS1_SHA256, digest.to_vec())]);
        let certs = cat_len_prefixed(&[self.key.cert_der.clone()]);
        let attrs: Vec<u8> = Vec::new();
        // v3 的 minSdk 不是 APK 的 minSdk，而是「该签名算法在 v3 里的最低支持版本」：
        // RSA-PKCS1-SHA256 是 24。apksigner 也是这么写的（实测 --min-sdk-version 21 出 24）。
        let v3_min = self.opts.min_sdk.max(V3_MIN_SDK_FOR_SHA256);

        let mut signed_data = Vec::new();
        signed_data.extend_from_slice(&lp(&digests));
        signed_data.extend_from_slice(&lp(&certs));
        signed_data.extend_from_slice(&v3_min.to_le_bytes());
        signed_data.extend_from_slice(&self.opts.max_sdk.to_le_bytes());
        signed_data.extend_from_slice(&lp(&attrs));

        let sig = self.key.sign(&signed_data)?;
        let signatures = cat_pairs(&[(SIG_ALG_RSA_PKCS1_SHA256, sig)]);
        let public_key = self.key.public_key_der()?;

        let mut signer =
            Vec::with_capacity(16 + signed_data.len() + signatures.len() + public_key.len());
        signer.extend_from_slice(&lp(&signed_data));
        signer.extend_from_slice(&v3_min.to_le_bytes());
        signer.extend_from_slice(&self.opts.max_sdk.to_le_bytes());
        signer.extend_from_slice(&lp(&signatures));
        signer.extend_from_slice(&lp(&public_key));
        Ok(signer)
    }
}

impl BlockSigner for ApkSigner {
    fn make_blocks(&self, content_digest: &[u8]) -> ep_apk::Result<Vec<SignBlock>> {
        let mut blocks: Vec<SignBlock> = Vec::new();
        if self.opts.v2 {
            let signer = self
                .v2_signer(content_digest)
                .map_err(|e| ep_apk::ApkError::Invalid(e.to_string()))?;
            // 双层：外层 encseq({ encseq(signers) })
            blocks.push((V2_BLOCK_ID, cat_len_prefixed(&[cat_len_prefixed(&[signer])])));
        }
        if self.opts.v3 {
            let signer = self
                .v3_signer(content_digest)
                .map_err(|e| ep_apk::ApkError::Invalid(e.to_string()))?;
            blocks.push((V3_BLOCK_ID, cat_len_prefixed(&[cat_len_prefixed(&[signer])])));
        }
        Ok(blocks)
    }
}

/// 给计划补上 v1 的三件（MANIFEST.MF / CERT.SF / CERT.RSA）。
pub fn with_v1_entries(plan: &Plan, signer: &ApkSigner) -> SignResult<Plan> {
    let mut entries = plan.entries.clone();
    if signer.opts.v1 {
        let digests: Vec<(String, [u8; 32])> = entries
            .iter()
            .filter(|e| !is_signature_entry(&e.name))
            .map(|e| (e.name.clone(), e.sha256))
            .collect();
        let files = v1::build_v1(&digests, &signer.key, signer.opts.v2 || signer.opts.v3)?;
        for (name, data) in [
            ("META-INF/MANIFEST.MF", files.manifest),
            ("META-INF/CERT.SF", files.sf),
            ("META-INF/CERT.RSA", files.rsa),
        ] {
            entries.push(PlannedEntry::from_plain(name, &data, true, 0, 0x21)?);
        }
    }
    Ok(Plan {
        entries,
        comment: plan.comment.clone(),
        detected: plan.detected.clone(),
    })
}

/// 签名并写出完整 APK。
pub fn sign_plan<W: std::io::Write>(plan: &Plan, signer: &ApkSigner, out: W) -> SignResult<u64> {
    let filled = with_v1_entries(plan, signer)?;
    let has_block = signer.opts.v2 || signer.opts.v3;
    if !has_block {
        return Err(SignError::Format(
            "v2/v3 都关时无法写入签名块（v1-only 需要另走 JAR 重打包路径）".into(),
        ));
    }
    let n = write_apk(&filled, Some(signer), out)?;
    Ok(n)
}

/// SHA-256 十六进制（外部做指纹用）。
pub fn sha256_hex(bytes: &[u8]) -> String {
    use sha2::Digest;
    let mut h = Sha256::new();
    h.update(bytes);
    h.finalize().iter().map(|b| format!("{b:02x}")).collect()
}
