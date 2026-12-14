//! 工具链目录的形状与定位。
//!
//! 两种来源都认：
//! - 下载安装的：`<root>/unpacked/jre`、`<root>/unpacked/erbcc`（`ep-toolchain` 的解包约定）
//! - 用户手指定的：`<root>/jre`、`<root>/erbcc`
//!
//! 判据只有一条：`bin/java.exe` 与 `lib/*.jar` 都在。

use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub struct ToolchainPaths {
    pub java: PathBuf,
    pub lib: PathBuf,
    /// erbcc 的安装目录（`lib/` 的父目录）。
    pub erbcc_home: PathBuf,
    pub home: PathBuf,
}

fn pick(root: &Path, name: &str) -> Option<PathBuf> {
    let a = root.join(name);
    if a.is_dir() {
        return Some(a);
    }
    let b = root.join("unpacked").join(name);
    if b.is_dir() {
        return Some(b);
    }
    None
}

/// 找一份能用的工具链；找不到时给一句人话。
pub fn locate(root: &Path) -> Result<ToolchainPaths, String> {
    let jre = pick(root, "jre").ok_or_else(|| {
        format!(
            "工具链不完整：{} 下没有 jre 目录（需要 jre/bin/java.exe）",
            root.display()
        )
    })?;
    let java = jre.join("bin").join("java.exe");
    if !java.is_file() {
        return Err(format!("工具链不完整：{} 不存在", java.display()));
    }
    let erbcc = pick(root, "erbcc").ok_or_else(|| {
        format!(
            "工具链不完整：{} 下没有 erbcc 目录（需要 erbcc/lib/*.jar）",
            root.display()
        )
    })?;
    let lib = if erbcc.join("lib").is_dir() {
        erbcc.join("lib")
    } else {
        return Err(format!("工具链不完整：{} 不存在", erbcc.join("lib").display()));
    };
    Ok(ToolchainPaths {
        java,
        lib,
        erbcc_home: erbcc,
        home: root.to_path_buf(),
    })
}

/// 只判「有没有」，不解释原因。
pub fn is_ready(root: &Path) -> bool {
    locate(root).is_ok()
}
