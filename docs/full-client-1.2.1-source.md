# 完整版客户端与 perf6 引擎源码（1.2.1）说明

日期：2026-12-19

本仓库补充保存完整版 Android 客户端（1.2.1 / versionCode 10）与最新内存优化版
（perf6）对应的引擎源码；不修改仓库根 `README.md`，也不改变主 App 与 Windows 的
现有源码树。

## 目录

| 目录 | 内容 |
|---|---|
| `android-client/` | 完整版客户端 1.2.1（perf6 状态）源码快照：`app/src` 代码/资源/语言/远程前端、Gradle 构建文件、`docs/`、`tools/i18n`、`tools/remote`、`tools/optional-backends` 的脚本与清单 |
| `src/llama.cpp-fork-perf6/` | `F:\Diskinfer\src\llama.cpp-fork` 的 perf6 引擎 fork 源码快照（紧凑词表/有序 BPE 合并、采样快速路径、mmap 图元数据、4 MiB 权重池、KV64、单输出/所有权优化等） |
| `src/llama.cpp-fork/` | 主 App / Windows 1.2.0/1.3.0 使用的官方 fork（PLE、Qwen4、远程流式等），保持不变 |
| `windows/` | 已移出本仓库；Windows 1.3.0 源码与引擎 fork 现由 `Horn-Studio/diskinfer-desktop` 维护 |

## 与发布附件的对应关系

- 完整版 APK：`diskinfer-full-1.2.1-perf6.apk`（79,233,469 B，SHA-256
  `a73809f2b54f147ba3f03e60162caccc42707a7c9bee492c059184a12aaf7d78`）
- 正式完整版 APK：`diskinfer-full-1.2.1.apk`（86,734,209 B，SHA-256
  `2b2f1f8bbef946188735cd737c9359f31017b63df6d86e2fc462161f55d0941b`）
- 完整版源码附件：`diskinfer-full-release-source.zip`（含下述预编译二进制/载荷；
  本仓库 `android-client/` 是同一源码树去掉预编译二进制后的可读源码快照）

## 未纳入本目录的预编译产物

以下内容体积大且属于构建产物/二进制，仍随 Release 源码附件
`diskinfer-full-release-source.zip` 提供，或由对应源码构建：

- `android-client/app/src/main/jniLibs/`（预编译引擎/运行库）
- `android-client/tools/optional-backends/creation/payload/`（QNN/LocalDream 运行库）
- `android-client/tools/optional-backends/finetune/payload/`（qvac 训练后端包）
- `android-client/tools/optional-backends/out/`（后端打包输出）
- 构建目录、`dist/`、`local.properties`、`.bak`、运行日志/缓存

完整版客户端 `README.md` 等文档随源码快照保存在 `android-client/` 内；仓库根
`README.md` 保持本次发布前内容未改。

## 与主 fork 的关系

`src/llama.cpp-fork-perf6/` 与 `src/llama.cpp-fork/` 来自两条不同的 fork 工作线，
上游基线和 PLE/Windows 改动不同；本次只做原样归档，不将 perf 改动合并进主 fork，
避免影响主 App / Windows 的既有源码与构建基线。主 App 与 Windows 的源码、构建
仍使用各自的 fork；完整版 perf6 使用 `src/llama.cpp-fork-perf6/` 与 `android-client/`。
