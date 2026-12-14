//! 错误类型：所有失败都带「哪一步、哪个条目」，让上层能原样透给用户。

use std::fmt;

#[derive(Debug)]
pub enum ApkError {
    /// 结构解析失败（zip / AXML / arsc 任一层）。
    Format(String),
    /// 输入不满足前置条件（缺条目、值超长、找不到槽位…）。
    Invalid(String),
    /// 底层 IO。
    Io(std::io::Error),
}

impl fmt::Display for ApkError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ApkError::Format(s) => write!(f, "格式错误：{s}"),
            ApkError::Invalid(s) => write!(f, "参数不合法：{s}"),
            ApkError::Io(e) => write!(f, "IO 错误：{e}"),
        }
    }
}

impl std::error::Error for ApkError {}

impl From<std::io::Error> for ApkError {
    fn from(e: std::io::Error) -> Self {
        ApkError::Io(e)
    }
}

impl From<serde_json::Error> for ApkError {
    fn from(e: serde_json::Error) -> Self {
        ApkError::Format(format!("JSON: {e}"))
    }
}

pub type Result<T> = std::result::Result<T, ApkError>;

pub fn format_err<T>(msg: impl Into<String>) -> Result<T> {
    Err(ApkError::Format(msg.into()))
}

pub fn invalid<T>(msg: impl Into<String>) -> Result<T> {
    Err(ApkError::Invalid(msg.into()))
}
