# 安全政策（Security Policy）

## 支持的版本

EraPorter 是一次性冻结项目，安全修复只针对 `main` 分支的最新提交，不为历史版本或已发布的成品 APK 提供回溯更新。

## 如何报告安全漏洞

请不要把可利用的漏洞细节直接发在公开 Issue 里：

- **首选**：通过 GitHub 私密安全公告提交 —— <https://github.com/Poboking/EraPorter/security/advisories/new>
- 若入口不可用，可开一个公开 Issue，只写明「安全相关、请求私下联系」及大致影响面，不要附完整利用代码或敏感数据。

报告时请尽量注明：涉及的版本/commit（或成品 APK 的包名与 versionCode）、运行环境、复现步骤与影响范围。

## 范围

包括批量出包脚本与 EraPorter Studio 的不安全文件写入、路径穿越、压缩包解析、APK 签名与更新通道、补丁与补层流程中的不可信输入处理。游戏脚本语义、Kotlin 引擎内核与 Android 壳层分别属于 Kotera 与 eratw-pocket；游戏本体与第三方 Mod 内容属原作者，不在本仓处理范围。