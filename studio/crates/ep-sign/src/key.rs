//! 密钥与自签名证书。
//!
//! 产品口径是「内置一张固定证书」：跨机器、跨版本都能原地覆盖升级。
//! 所以证书一起打包进 `resources/keys/`，这里只负责生成（一次性）与读取。

use crate::der;
use crate::error::{SignError, SignResult};
use rsa::pkcs1v15::SigningKey;
use rsa::pkcs8::{DecodePrivateKey, EncodePrivateKey};
use rsa::signature::{SignatureEncoding, Signer};
use rsa::{RsaPrivateKey, RsaPublicKey};
use sha2::Sha256;

pub struct KeyMaterial {
    pub private: RsaPrivateKey,
    pub public: RsaPublicKey,
    pub cert_der: Vec<u8>,
}

impl KeyMaterial {
    pub fn generate(bits: usize, cn: &str, days: u32) -> SignResult<KeyMaterial> {
        let mut rng = rand::thread_rng();
        let private =
            RsaPrivateKey::new(&mut rng, bits).map_err(|e| SignError::Key(format!("生成密钥失败：{e}")))?;
        let public = RsaPublicKey::from(&private);
        let cert_der = self_signed_cert(&private, &public, cn, days)?;
        Ok(KeyMaterial {
            private,
            public,
            cert_der,
        })
    }

    pub fn private_pkcs8_der(&self) -> SignResult<Vec<u8>> {
        let d = self
            .private
            .to_pkcs8_der()
            .map_err(|e| SignError::Key(format!("导出 PKCS#8 失败：{e}")))?;
        Ok(d.as_bytes().to_vec())
    }

    pub fn from_pkcs8_der(key: &[u8], cert_der: Vec<u8>) -> SignResult<KeyMaterial> {
        let private = RsaPrivateKey::from_pkcs8_der(key)
            .map_err(|e| SignError::Key(format!("读取 PKCS#8 私钥失败：{e}")))?;
        let public = RsaPublicKey::from(&private);
        Ok(KeyMaterial {
            private,
            public,
            cert_der,
        })
    }

    /// 证书 DER → PEM（便于人眼核对与 openssl 交叉验证）。
    pub fn cert_pem(&self) -> String {
        crate::pem("CERTIFICATE", &self.cert_der)
    }

    pub fn sign(&self, msg: &[u8]) -> SignResult<Vec<u8>> {
        let sk = SigningKey::<Sha256>::new(self.private.clone());
        let sig = sk.sign(msg);
        Ok(sig.to_vec())
    }

    pub fn public_key_der(&self) -> SignResult<Vec<u8>> {
        use rsa::pkcs8::EncodePublicKey;
        let d = self
            .public
            .to_public_key_der()
            .map_err(|e| SignError::Key(format!("导出公钥失败：{e}")))?;
        Ok(d.as_bytes().to_vec())
    }
}

/// 自签名 X.509 v3（无扩展，够 Android 认）。
fn self_signed_cert(
    private: &RsaPrivateKey,
    public: &RsaPublicKey,
    cn: &str,
    days: u32,
) -> SignResult<Vec<u8>> {
    use rsa::pkcs8::EncodePublicKey;
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let not_before = now.saturating_sub(86_400);
    let not_after = now + (days as u64) * 86_400;

    let name = der::seq(&[der::set(&[der::seq(&[der::oid(der::OID_CN), der::utf8(cn)])])]);
    let validity = der::seq(&[time_der(not_before), time_der(not_after)]);
    let spki = public
        .to_public_key_der()
        .map_err(|e| SignError::Key(format!("导出公钥失败：{e}")))?
        .as_bytes()
        .to_vec();

    // 序列号：16 字节随机，最高位清零保证是正数。
    let mut serial = [0u8; 16];
    {
        use rand::RngCore;
        rand::thread_rng().fill_bytes(&mut serial);
        serial[0] &= 0x7f;
    }

    let tbs = der::seq(&[
        der::explicit0(&der::small_int(2)), // v3
        der::int(&serial),
        der::alg_sha256_rsa(),
        name.clone(),
        validity,
        name,
        spki,
    ]);

    let sig = {
        let sk = SigningKey::<Sha256>::new(private.clone());
        sk.sign(&tbs).to_vec()
    };

    Ok(der::seq(&[tbs, der::alg_sha256_rsa(), der::bit_string(&sig)]))
}

/// unix 秒 → X.509 的 Time：2050 前用 UTCTime，之后必须用 GeneralizedTime。
fn time_der(unix: u64) -> Vec<u8> {
    let (y, m, d, hh, mm, ss) = civil_time(unix);
    if y >= 2050 {
        der::generalized_time(&format!(
            "{:04}{:02}{:02}{:02}{:02}{:02}Z",
            y, m, d, hh, mm, ss
        ))
    } else {
        der::utctime(&format!(
            "{:02}{:02}{:02}{:02}{:02}{:02}Z",
            y % 100,
            m,
            d,
            hh,
            mm,
            ss
        ))
    }
}

fn civil_time(unix: u64) -> (i64, u32, u32, u32, u32, u32) {
    let days = (unix / 86_400) as i64;
    let secs = (unix % 86_400) as u32;
    let (y, m, d) = civil_from_days(days);
    (y, m, d, secs / 3600, (secs % 3600) / 60, secs % 60)
}

/// Howard Hinnant 的 civil_from_days。
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}
