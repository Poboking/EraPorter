//! zip 解包：复用 `ep-apk` 的 zip 解析（同一份代码，不再引第二个 zip 库）。
//!
//! 安全口径：条目名一律按「相对路径」校验，拒绝绝对路径 / 盘符 / `..`，
//! 免得一个恶意清单把文件写到工具链目录外面。

use crate::TcResult;
use ep_apk::zip;
use std::io::Write;
use std::path::{Component, Path};

/// 解包到 `out_dir`；`.complete` 存在就直接跳过（支持跨重启幂等）。
pub fn extract_zip(blob: &Path, out_dir: &Path) -> TcResult<()> {
    let done = out_dir.join(".complete");
    if done.exists() {
        return Ok(());
    }
    let data = std::fs::read(blob).map_err(|e| format!("读压缩包失败：{e}"))?;
    let ar = zip::parse(&data).map_err(|e| format!("压缩包解析失败：{e}"))?;

    if out_dir.exists() {
        std::fs::remove_dir_all(out_dir).map_err(|e| format!("清空旧解包目录失败：{e}"))?;
    }
    std::fs::create_dir_all(out_dir).map_err(|e| format!("建解包目录失败：{e}"))?;

    let mut count = 0usize;
    for e in &ar.entries {
        if e.is_dir() {
            continue;
        }
        let rel = safe_rel(&e.name)?;
        let target = out_dir.join(rel);
        if let Some(p) = target.parent() {
            std::fs::create_dir_all(p).map_err(|e| format!("建子目录失败：{e}"))?;
        }
        let bytes = ar
            .data_of(&data, e)
            .map_err(|err| format!("解出 {} 失败：{err}", e.name))?;
        let mut f = std::fs::File::create(&target)
            .map_err(|e| format!("写 {} 失败：{e}", target.display()))?;
        f.write_all(&bytes)
            .map_err(|e| format!("写 {} 失败：{e}", target.display()))?;
        count += 1;
    }
    std::fs::write(&done, format!("{count}\n")).map_err(|e| format!("写完成标记失败：{e}"))?;
    Ok(())
}

fn safe_rel(name: &str) -> TcResult<std::path::PathBuf> {
    let p = Path::new(name);
    for c in p.components() {
        match c {
            Component::Normal(_) => {}
            _ => return Err(format!("压缩包里有不安全的路径：{name}")),
        }
    }
    Ok(p.to_path_buf())
}
