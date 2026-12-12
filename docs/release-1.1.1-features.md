# 1.1.1 后续功能：Qwen4 缓存、桌面端远程连接、在线更新

日期：2026-12-12

本文件记录 1.1.1 发布后又合入的功能，正式发版说明仍以 `UPDATE-1.1.1.md` 为准。
两份 APK 都保持 `versionName=1.1.1`、`versionCode=8`，与线上旧 1.1.1 通过 versionCode 区分。

## 1. Qwen4 35B 支持与缓存（主 App）

模型 `Qwen4-35B-A3B-UD-Q2_K_XL`（qwen4exp，256 专家/层 top-8，PLE 表 10.9 GB）：

- 检测到 `qwen4exp` 自动给引擎加 `--moe`，内存池下限提到 32 MiB；否则默认 64 MiB 内存池
  会在第一个 MoE 节点要求 98 MiB 整专家张量并崩溃。
- 首次加载弹出两个实验性缓存设置：
  1. **热专家缓存**：0–按 RAM 自动上限、4 MiB 步进，默认 32/64/128/256 MiB（按 4/8/12/16 GB）。
  2. **固定权重缓存**：0–可用内存 1/4 上限、64 MiB 步进，默认 256/512/1024/1536/2048 MiB；
     选中后内存池自动放大到“缓存 + 128 MiB”。
  选择保存到设置，下次加载直接沿用；改动会触发引擎重启。
- 引擎新增两个独立缓存（都通过环境变量开启）：
  - `LLAMA_DISK_PIN_MB`：把 output/attention 等**每 token 必读的固定权重**整张钉在内存池里，
    不参与 LRU 淘汰（命中率 100%）；
  - `LLAMA_DISK_HOT_MB`：每层 top-K 热专家切片（`LLAMA_DISK_HOT_MODE=lru|epoch`、
    `LLAMA_DISK_HOT_WARMUP`、`LLAMA_DISK_HOT_REFRESH`），默认 LRU。
- 宿主实测（同一 prompt，12 token，8 线程）：

| 配置 | 每 token 读盘 | 生成速度 |
|---|---:|---:|
| 基线（内存池 32 MiB，仅 --moe） | 2.87 GB | 0.94–0.97 tok/s |
| 热专家 512 MiB | 2.75 GB | 0.98 tok/s |
| 固定权重 1200 MiB（池 1600 MiB） | 1.82 GB | 1.12 tok/s |
| 固定权重 1600 MiB（池 2048 MiB） | **1.35 GB** | **1.39 tok/s** |

结论：固定权重缓存是主要收益（读盘 −53%、速度 +48%）；热专家命中率受专家分布限制
（每层 top-8 只覆盖后续选择约 20%，跨对话 top-8 重合度仅 3–11%），作为小预算补充保留。

## 2. 桌面端远程连接（替代旧“远程模型（网盘）”）

### 桌面端（`F:\Diskinfer\windows-app`，源码已改）

- 侧栏新增「远程连接」：选择/拖入 GGUF（分片选第一片）、可选单文件拆成 llama.cpp 分片
  （`app/gguf_split.py`，逐片回读校验）、填端口/Token、点「开始」后显示
  `http://<LAN IP>:<端口>`、二维码、manifest/分片 URL；可停止共享。
- 远程 Range 服务监听 `0.0.0.0`，`GET/HEAD /api/remote/model/<id>/<shard>` 支持
  200/206/416、`bytes=start-end` / `start-` / `-suffix`；常数内存；Token 支持 Bearer 与 `?token=`。
- 协议细节见 `docs/desktop-remote-connection.md`（Android 对接字段）。
- 桌面端不再提供旧的“网络流式下载模型”逻辑（原桌面源码本就没有该服务端实现，旧逻辑只在 Android 端）。

### Android 端（主 App）

- 「添加模型」对话框改为两项：**从本地文件选择** / **从 DiscInfer 桌面端获取**。
- 后者填 `IP[:端口]`（+可选口令）→「搜索」→ 列出桌面端共享模型（名称/架构/大小/分片数）
  → 点选后为每个分片建立本地稀疏文件、只预取 `header_bytes`（32 MiB）→ 加入模型列表。
- 引擎启动时开启本机 Range 代理，把 `LLAMA_DISK_REMOTE_URL` 设为
  `http://127.0.0.1:<port>/model{}`，`{}` 按分片序号映射到桌面端各分片 URL。
- 旧的「远程模型（网盘）」设置卡片、WebView 抓直链、`RemoteModelManager` 已删除。
- 模拟器实测（emulator-5556 ↔ 10.0.2.2，PC 共享 3 分片 0.8B MoE）：
  - 扫描、挂载、加入列表 ✓；引擎启动并进入「引擎已就绪」✓；
  - 已加 HTTP/1.1 keep-alive：桌面端 Range 服务支持长连接；Android 代理对每个分片维护
    上游连接池、引擎对每个线程/分片复用 socket；挂载和加载明显变快（加载约 20 s 内就绪）。
  - 生成仍受**带宽**限制：模拟器通过 10.0.2.2 到宿主 NAT 实测只有约 10 MB/s，0.8B 模型
    一个 token 要读几百 MB，因此预填充约 50 s/token；真机 Wi-Fi/千兆局域网会快很多，
    但大模型（35B 约 2.6 GB/token）仍不适合长期远程推理，适合试玩/小模型。
  - 已知问题：会话里旧的超时错误提示会保留，不代表当前请求失败；界面进度仍在刷新。
  - 下载链路对“简单 HTTP 服务偶发少几个字节后关闭”做了渐进补齐（丢多少补多少），
    挂载阶段已稳定。

## 3. App 内更新（ModelScope）

- 每次启动拉取
  `https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json`
  （带时间戳防缓存），发现 `versionCode > 当前` 弹窗，四个选项：
  **取消**（下次启动再提醒）/ **本版本不提醒** / **不再提醒更新** / **更新**。
- 更新走系统 DownloadManager 下载到应用外部文件目录，完成后校验 `size`/`sha256`，
  再用 FileProvider 拉起安装界面。
- manifest 里同时提供 engines/backends 最新版本供设置页后续做组件更新（本版先落 App 更新 UI）。
- 需要 `REQUEST_INSTALL_PACKAGES` 权限 + `FileProvider`（已加）。

## 4. 完整版客户端可选后端（`F:\Diskinfer\android-client`）

- 微调 / 画图 Tab 默认隐藏，只有导入对应 `engine.json` 的 zip 后才出现；卸载后隐藏。
- 设置页新增独立「可选引擎」分区：状态、已安装列表、导入 zip、卸载。
- 注册 VIEW/SEND intent-filter，分享/打开 zip 可自动导入。
- 内置资产（qvac 训练包、QNN/DiT 运行库）移出 APK，APK 从 202 MB 降到 **82.65 MiB**。
- 现成导入包：`F:\Diskinfer\android-client\tools\optional-backends\out\`
  `finetune-1.0.0-qvac-arm64.zip`、`creation-1.0.0-localdream-arm64.zip`。
- 设备端实测（emulator-5556，x86_64）：默认只有 模型/对话/集群/设置 四个 Tab；设置 →
  「可选引擎」导入一个 x86_64 测试 zip 后，列表显示「已安装 v1.0.0」且底部出现「微调」Tab；
  点卸载后显示「已卸载可选引擎，对应 Tab 已隐藏」、Tab 消失。真机 arm64 的 qvac/creation
  包（ABI=arm64-v8a）在 x86_64 模拟器上会被 ABI 校验拒绝，属预期；分享/打开 zip 自动导入
  仍未实测。

## 5. 构建环境（重要）

默认 JDK 25 + Kotlin 2.2.10 会让 Kotlin 编译器内部崩溃
（`BackendException: Exception during IR lowering / VerifyError`），且 Gradle build cache
会掩盖问题直到真正重编译。现在固定使用：

- JDK 21：`%USERPROFILE%\.gradle\jdks\msft-21`
- Kotlin compose 插件 2.2.20（两个仓库都已改）
- 构建：`.\gradlew.bat --no-daemon assembleRelease "-Dorg.gradle.java.home=$env:USERPROFILE\.gradle\jdks\msft-21"`

## 6. 产物与后续

- 主 App APK：`H:\Diskinfer-Release-20261128\diskinfer-android\app\build\outputs\apk\release\app-release.apk`
  （34,993,129 B，versionCode 8 / 1.1.1，sha256 4fd48f14…）
- 完整版 APK：`F:\Diskinfer\android-client\app\build\outputs\apk\release\app-release.apk`
  （86,703,613 B，versionCode 8 / 1.1.1，sha256 468866d2…）
- Android 引擎三 ABI 已用新代码重建（`build/out/app-engines` → `jniLibs`）。
- 待办：远程推理代理连接复用/预取；组件（引擎/后端）更新页；可选后端设备端实测；
  Qwen4 35B 远程整链路（27 GB）实测。


## 7. 正式发布地址（ModelScope，公开免 key）

- 主 App：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.1.1.apk
  （sha256 08bd522bb686007f8b9327a2d302af6efce68ca5ca1532be670a68cd523546c5）
- 完整版：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.1.1.apk
  （sha256 93d09ab0ec8db093096c16b047ce5adb4d96f1939d099f18b3346945288c6af1）
- manifest：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
  （sha256 1be175953102c08aad3d9b6c72a16a3b1b8a078af31c465fecf24e77e800ce4d，19 个文件）
- 引擎 13 个包、后端 4 个包在 `engines/<name>/1.1.1/`、`backends/<name>/1.0.0/`。
- 风险：两个 APK 目前仍是 debug 签名，公开生产分发前需换正式 keystore；ModelScope 不适合作为唯一分发渠道。

## 8. 后续补强与设备验证（2026-12-13）

### 远程连接性能
- 桌面端 Range 服务改为 HTTP/1.1 keep-alive（空闲 180 s 关闭）；Android 代理对每个分片维护
  上游连接池；引擎每个线程/每个分片复用 socket；大于 2 MiB 的 Range 请求拆成 4 路并行拉取。
- 模拟器（10.0.2.2 NAT）上 0.8B 远程预填充从约 50 s/token 降到约 4 s/token。
- **Qwen4 35B 远程验证成功**：桌面端共享 27.68 GB 两分片，Android 挂载后
  **15 秒内「引擎已就绪」**，对话预填充持续前进（约 20–25 s/token，209 s 到 9/19 token），
  无崩溃。详见 `docs/remote-qwen4-35b-validation.md` 和 `verify-remote-qwen4/` 截图。

### 组件更新 UI（主 App）
- 设置 → 引擎 → 「检查组件更新」：拉 ModelScope manifest，按 ABI 过滤后列出
  引擎/后端最新版本与已装版本，支持「下载并安装」：下载 → size/sha256 校验 →
  FileProvider Uri → 现有 `importEnginePack` 导入。
- 设备实测：x86_64 模拟器上「发现 8 个组件包，其中 6 个可更新」，下载安装
  `diskinfer-x86_64` 后引擎列表出现「导入引擎 · 架构 x86_64」并可直接删除。

### 完整版客户端更新检查
- 完整版（`F:\Diskinferndroid-client`）移植同一套更新检查，按 `kind="app-full"` 选择
  完整版 APK（不会误选主包），四选项弹窗 + DownloadManager 下载 + sha256 校验 + 安装。
- 同时保留可选后端导入/卸载；**share/open-with zip 自动导入设备实测通过**：
  向 app 发送 `ACTION_SEND application/zip`（file:// zip + 读存储权限）后底部出现「微调」Tab。

### i18n
- 主 App en.json +60 / zh-TW.json +60；完整版各 +59（含组件更新、更新弹窗、可选引擎等新文案）。
- 设备实测切英文后新文案生效（如 “Check for component updates” / “Check”）。
- 带 `${...}` 动态拼接的整句 i18n 系统无法命中，保持中文回落（已列出清单）。

### 最终 APK
- 主 App：34,993,089 B，sha256 `4FD48F1418A81BB77AA5CC7D47F7D4DDB06ABC0E0939AEAD93BBE8A04E6480ED`
- 完整版：86,680,961 B，sha256 `468866D229CEEDD55E8AA3DA938EFC726FD223BDD4BC40F319076148D34152FC`
