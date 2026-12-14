//! 认出游戏根，并算出「哪些文件要进 APK 的 assets」。
//!
//! 口径来自壳层自己：`GameAssetInstaller.DATA_DIRS = CSV/resources/sound/plugins/bad/ERB/XML`，
//! 根配置是 `emuera.config` / `setting.json`，程序本体是 `erbc.v1/`。ERB 目录里**源码不进包**
//! （编译产物已经取代它），只有 `.ERD` 关键字表和 xml/txt 数据文件要随包。

use std::path::{Path, PathBuf};

/// 首启解包器会递归落盘的语料目录（顺序即展示顺序）。
pub const DATA_DIRS: [&str; 7] = ["CSV", "resources", "sound", "plugins", "bad", "ERB", "XML"];

/// 只拷一次的根配置文件。
pub const ROOT_FILES: [&str; 4] = ["emuera.config", "setting.json", "_default.config", "_fixed.config"];

/// 一个要写进 APK 的文件。
#[derive(Debug, Clone)]
pub struct Asset {
    /// APK 内的条目名，已带 `assets/` 前缀。
    pub name: String,
    pub path: PathBuf,
    pub size: u64,
}

/// 探测结果。
#[derive(Debug, Clone, Default)]
pub struct Game {
    /// 游戏根（`ERB/`、`CSV/` 那一层）。
    pub root: PathBuf,
    /// 猜出来的标题（用户可改）。
    pub title: String,
    /// 传给 erbcc 的语料目录（通常是 `<root>/ERB`）。
    pub corpus: PathBuf,
    pub erb_files: usize,
    pub erb_bytes: u64,
    /// 实际存在的随包目录。
    pub dirs: Vec<String>,
    pub config: Option<PathBuf>,
    pub setting: Option<PathBuf>,
    /// 已有的编译产物目录（`erbc.v1` 的父目录）。
    pub erbc: Option<PathBuf>,
    /// 随包素材合计（不含 erbc）。
    pub payload_bytes: u64,
    pub payload_files: usize,
    /// 不致命但该告诉用户的事。
    pub warnings: Vec<String>,
}

impl Game {
    /// 该不该拦下用户：连一个 .erb 都没有就没法编，直接判死。
    pub fn is_viable(&self) -> bool {
        self.erb_files > 0 || self.erbc.is_some()
    }
}

fn has_erb_dir(d: &Path) -> bool {
    d.join("ERB").is_dir() || d.join("erb").is_dir()
}

fn looks_like_game(d: &Path) -> bool {
    if !d.is_dir() {
        return false;
    }
    if has_erb_dir(d) {
        return true;
    }
    // 没有 ERB/ 目录，但根上就散着 .erb（少数老游戏这样）
    count_erb_shallow(d) > 0
}

fn count_erb_shallow(d: &Path) -> usize {
    let Ok(rd) = std::fs::read_dir(d) else {
        return 0;
    };
    rd.filter_map(|e| e.ok())
        .filter(|e| {
            e.path().is_file()
                && e.path()
                    .extension()
                    .map(|x| {
                        let x = x.to_string_lossy().to_ascii_lowercase();
                        x == "erb" || x == "erh"
                    })
                    .unwrap_or(false)
        })
        .count()
}

fn find_root(input: &Path) -> Option<PathBuf> {
    if looks_like_game(input) {
        return Some(input.to_path_buf());
    }
    // 压缩包常见「解出来多套一层目录」，最多往下找三层，取第一个像样的
    let mut level: Vec<PathBuf> = vec![input.to_path_buf()];
    for _ in 0..3 {
        let mut next = Vec::new();
        for d in level {
            let Ok(rd) = std::fs::read_dir(&d) else {
                continue;
            };
            for e in rd.flatten() {
                let p = e.path();
                if !p.is_dir() {
                    continue;
                }
                if looks_like_game(&p) {
                    return Some(p);
                }
                next.push(p);
            }
        }
        if next.is_empty() {
            break;
        }
        level = next;
    }
    None
}

fn is_erb_source(name: &std::ffi::OsStr) -> bool {
    let s = name.to_string_lossy().to_ascii_lowercase();
    s.ends_with(".erb") || s.ends_with(".erh")
}

fn walk(dir: &Path, skip_erb_source: bool, out: &mut Vec<(PathBuf, u64)>) {
    let Ok(rd) = std::fs::read_dir(dir) else {
        return;
    };
    for e in rd.flatten() {
        let p = e.path();
        let Ok(md) = e.metadata() else { continue };
        if md.is_dir() {
            walk(&p, skip_erb_source, out);
        } else if md.is_file() {
            if skip_erb_source && is_erb_source(&p.file_name().unwrap_or_default()) {
                continue;
            }
            out.push((p, md.len()));
        }
    }
}

/// 找 `erbc.v1/`（编译产物）。先看游戏根，再看 `build/erbc-out`。
fn find_erbc(root: &Path) -> Option<PathBuf> {
    let direct = root.join("erbc.v1");
    if direct.join("program.erbc").is_file() || direct.join("program.parts").is_file() {
        return Some(root.to_path_buf());
    }
    let alt = root.join("build").join("erbc-out");
    if alt.join("erbc.v1").is_dir() {
        return Some(alt);
    }
    None
}

fn title_of(root: &Path) -> String {
    // 目录名就是最可靠的线索：整合包的名字基本都在这儿
    let raw = root
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_default();
    let t = raw.trim().trim_end_matches('\\').trim_end_matches('/').to_string();
    if t.is_empty() {
        "未命名游戏".to_string()
    } else {
        t
    }
}

/// 探测一个目录（已解包的）。
pub fn detect(input: &Path) -> Result<Game, String> {
    if !input.exists() {
        return Err(format!("路径不存在：{}", input.display()));
    }
    let root = find_root(input).ok_or_else(|| {
        format!(
            "{} 里没找到 era 游戏：既没有 erb/ 目录，也没有任何 .erb 文件。\n\
             请选择游戏根目录（里面有 erb、CSV、resources 那一层）。",
            input.display()
        )
    })?;

    let mut g = Game {
        title: title_of(&root),
        root: root.clone(),
        ..Default::default()
    };

    // 语料目录：优先 ERB/，其次根
    let erb_dir = if root.join("ERB").is_dir() {
        root.join("ERB")
    } else if root.join("erb").is_dir() {
        root.join("erb")
    } else {
        root.clone()
    };
    g.corpus = erb_dir.clone();

    // 统计 .erb/.erh（递归）
    let mut files = Vec::new();
    walk(&erb_dir, false, &mut files);
    for (p, len) in &files {
        if !is_erb_source(p.file_name().unwrap_or_default()) {
            continue;
        }
        g.erb_files += 1;
        g.erb_bytes += *len;
    }

    for d in DATA_DIRS {
        if root.join(d).is_dir() {
            g.dirs.push(d.to_string());
        }
    }
    for f in ROOT_FILES {
        let p = root.join(f);
        if p.is_file() {
            if f == "emuera.config" {
                g.config = Some(p);
            } else if f == "setting.json" {
                g.setting = Some(p);
            }
        }
    }

    g.erbc = find_erbc(&root);

    // 素材总量
    let mut all = Vec::new();
    for d in &g.dirs {
        walk(&root.join(d), d == "ERB", &mut all);
    }
    g.payload_bytes = all.iter().map(|(_, n)| *n).sum();
    g.payload_files = all.len();
    for f in ROOT_FILES {
        let p = root.join(f);
        if let Ok(md) = std::fs::metadata(&p) {
            g.payload_bytes += md.len();
            g.payload_files += 1;
        }
    }

    if g.dirs.iter().all(|d| d != "CSV") {
        g.warnings.push("没有 CSV/ 目录：角色与口上的数值表会全部缺席，进游戏大概率报错。".into());
    }
    if g.dirs.iter().all(|d| d != "resources") {
        g.warnings
            .push("没有 resources/ 目录：图片与字体素材缺失，画面会是空的。".into());
    }
    if g.config.is_none() {
        g.warnings
            .push("没有 emuera.config：壳层会用内置默认值，字体和编码可能需要进游戏后手动调。".into());
    }
    if g.erbc.is_some() {
        g.warnings
            .push("游戏目录里已经有 erbc.v1，将跳过编译直接用它。".into());
    }

    Ok(g)
}

/// 把「该进包的东西」列成 APK 条目。
///
/// `erbc_dir` 是编译产物所在的父目录（里面有 `erbc.v1/`）。
pub fn assets(g: &Game, erbc_dir: Option<&Path>) -> Result<Vec<Asset>, String> {
    let mut out = Vec::new();
    let mut push = |name: String, path: PathBuf, size: u64| {
        out.push(Asset { name, path, size });
    };

    for d in &g.dirs {
        let base = g.root.join(d);
        let mut files = Vec::new();
        walk(&base, d == "ERB", &mut files);
        for (p, len) in files {
            let rel = p
                .strip_prefix(&base)
                .map_err(|_| format!("路径越界：{}", p.display()))?
                .to_string_lossy()
                .replace('\\', "/");
            push(format!("assets/{d}/{rel}"), p, len);
        }
    }
    for f in ROOT_FILES {
        let p = g.root.join(f);
        if let Ok(md) = std::fs::metadata(&p) {
            if md.is_file() {
                push(format!("assets/{f}"), p, md.len());
            }
        }
    }

    if let Some(dir) = erbc_dir {
        let v1 = dir.join("erbc.v1");
        let mut files = Vec::new();
        walk(&v1, false, &mut files);
        if files.is_empty() {
            return Err(format!("编译产物目录是空的：{}", v1.display()));
        }
        let mut has_program = false;
        for (p, _len) in &files {
            let name = p.file_name().unwrap_or_default().to_string_lossy().to_string();
            if name == "program.erbc" || name == "program.meta" || name == "program.parts" {
                has_program = true;
            }
        }
        if !has_program {
            return Err(format!(
                "{} 里没有 program.erbc / program.meta：编译没真正产出程序。",
                v1.display()
            ));
        }
        for (p, len) in files {
            let rel = p
                .strip_prefix(&v1)
                .map_err(|_| format!("路径越界：{}", p.display()))?
                .to_string_lossy()
                .replace('\\', "/");
            push(format!("assets/erbc.v1/{rel}"), p, len);
        }
    }

    Ok(out)
}
