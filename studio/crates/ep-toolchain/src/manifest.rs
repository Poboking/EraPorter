//! 工具链清单：一个 JSON 描述「要下什么、多大、校验值、备用镜像」。

use crate::TcResult;

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct Manifest {
    /// 清单版本；变了就重下（印章据此判失效）。
    pub version: String,
    #[serde(default)]
    pub packages: Vec<Package>,
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct Package {
    pub id: String,
    /// `file`（原样落盘）或 `zip`（下载后解包）。
    #[serde(default = "default_kind")]
    pub kind: String,
    pub url: String,
    /// 备用源，按顺序回退。
    #[serde(default)]
    pub mirrors: Vec<String>,
    /// 字节数（进度条总量与续传完整性都靠它）。
    pub size: u64,
    /// 小写十六进制 sha256。
    pub sha256: String,
}

fn default_kind() -> String {
    "file".to_string()
}

impl Manifest {
    pub fn parse(bytes: &[u8]) -> TcResult<Manifest> {
        let m: Manifest =
            serde_json::from_slice(bytes).map_err(|e| format!("工具链清单解析失败：{e}"))?;
        if m.packages.is_empty() {
            return Err("工具链清单里没有任何包".into());
        }
        for p in &m.packages {
            if p.sha256.len() != 64 || !p.sha256.chars().all(|c| c.is_ascii_hexdigit()) {
                return Err(format!("包 {} 的 sha256 不是 64 位十六进制", p.id));
            }
            if p.kind != "file" && p.kind != "zip" {
                return Err(format!("包 {} 的 kind 只能是 file / zip", p.id));
            }
        }
        Ok(m)
    }

    pub fn total_bytes(&self) -> u64 {
        self.packages.iter().map(|p| p.size).sum()
    }
}
