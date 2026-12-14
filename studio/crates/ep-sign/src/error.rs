use std::fmt;

#[derive(Debug)]
pub enum SignError {
    Key(String),
    Format(String),
    Io(std::io::Error),
}

impl fmt::Display for SignError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SignError::Key(s) => write!(f, "密钥错误：{s}"),
            SignError::Format(s) => write!(f, "签名格式错误：{s}"),
            SignError::Io(e) => write!(f, "IO 错误：{e}"),
        }
    }
}

impl std::error::Error for SignError {}

impl From<std::io::Error> for SignError {
    fn from(e: std::io::Error) -> Self {
        SignError::Io(e)
    }
}

impl From<ep_apk::ApkError> for SignError {
    fn from(e: ep_apk::ApkError) -> Self {
        SignError::Format(e.to_string())
    }
}

pub type SignResult<T> = std::result::Result<T, SignError>;

/// DER → PEM。
pub fn pem(label: &str, der: &[u8]) -> String {
    use base64::Engine;
    let b64 = base64::engine::general_purpose::STANDARD.encode(der);
    let mut out = format!("-----BEGIN {label}-----\n");
    for chunk in b64.as_bytes().chunks(64) {
        out.push_str(std::str::from_utf8(chunk).unwrap_or(""));
        out.push('\n');
    }
    out.push_str(&format!("-----END {label}-----\n"));
    out
}
