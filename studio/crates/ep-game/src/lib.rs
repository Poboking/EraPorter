//! 从「用户的 era 游戏目录/压缩包」到「一个可安装的 APK」。
//!
//! 这一层不碰字节格式（那在 `ep-apk` / `ep-sign`），也不管下载（那在 `ep-toolchain`），
//! 只做三件事：认出游戏根、把该进包的东西列出来、按顺序把它们走完。

pub mod detect;
pub mod build;
pub mod toolchain;

pub use build::{build, BuildOptions, BuildResult, Phase, Progress};
pub use detect::{detect, Asset, Game};
pub use toolchain::{locate as locate_toolchain, ToolchainPaths};
