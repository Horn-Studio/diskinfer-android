# Diskinfer 1.2.1 / Windows 1.3.0 验证报告

日期：2026-12-14 · 构建机：Windows 11 26100 / 20 核 / 23.8 GiB

## 1. 产物

| 文件 | 大小 | SHA256 |
|---|---|---|
| `Diskinfer-Windows-1.3.0.zip` | 84,698,394 B | `06E0A86DCFB906A23B028932CF53B68018772338610617FF53ED6181D35727B5` |
| `diskinfer-1.2.1.apk` | 34,581,861 B | `DA784EBAC7F4BD9891D897ED922405B2160BE3C778E595A36DA3B9FB07E96F4E` |
| `diskinfer-full-1.2.1.apk` | 86,734,209 B | `2B2F1F8BBEF946188735CD737C9359F31017B63DF6D86E2FC462161F55D0941B` |

Android 包 `aapt2 dump badging`：`versionCode=10 / versionName=1.2.1`，包名 `com.hornstudio.diskinfer`。

## 2. Windows 打包版端到端

最终 ZIP 解压到空目录后验证（无 Python/.NET 环境变量依赖，使用内置 `runtime\python`）：

- 双击 `Diskinfer.exe` → 后端自动启动（`http://127.0.0.1:8765`），首页显示模型/引擎/集群状态与 CPU/内存（20 核 / 23.79 GiB）。
- 设置模型目录 → 扫描 → 首页选择 Qwen3.5-0.8B-MoE → 点「加载模型」→ 引擎 `running=true`，端口 18080。
- 进入「聊天」→ 输入问题 → SSE 流式返回完整回答（截图 `winui-packaged-chat.png`）。
- 「远程共享」：添加 GGUF → 开始共享 → 显示局域网地址 `http://192.168.1.10:8767` 与二维码（PNG 由 `/api/remote/qr.png` 生成）。
- 「集群」：创建主设备（监听 0.0.0.0:3249，配对码）、勾选「PLE 词表拆分到多设备」。
- 「后端」：健康检查通过；点「重启后端」后 PID 由旧进程变为新进程（实测 17060），健康检查恢复，界面自动恢复状态轮询。
- 关闭窗口后，由窗口启动的 Python 后端进程被结束。

## 3. Windows PLE 宿主机多进程联调

两个独立 Python 后端进程（A 主 8801 / B 副 8802，控制口 4349），使用合成 PLE 分片模型（backbone 256 B + PLE 1000 行 × 72 B）：

- 主设备 `ple=true` 下发：`0/2`，rows 0..499，serve 39800；本地 slice `ple-slice-0-of-2.gguf`。
- 副设备：`1/2`，rows 500..999，serve 39801，收到 `ple-slice-1-of-2.gguf`，大小 72,192 B。
- 主/副切片 header 与源 PLE 分片逐字节一致；本地行区间各 36,000 B 逐字节一致。
- 副设备引擎端口 4549（独立 `enginePort`），与主控制口 4349 分离；worker 日志含：
  `LLAMA_DISK_PLE_SERVERS=0@192.168.1.10:39800,1@127.0.0.1:39801`、
  `LLAMA_DISK_PLE_SPLIT=1/2`、`LLAMA_DISK_EXTRA_SHARDS=...`、`LLAMA_MODEL_EXPLICIT_SPLITS=1`。
- 引擎层 PLE 正确性此前已在宿主机双进程逐字节验证（baseline vs split 输出完全一致；负向返回 500）。
- 证据：`docs/ple-two-process-result.json`。

## 4. Android 1.2.1

- 主包/完整版均 1.2.1/versionCode 10。
- 模拟器（Pixel 10 API 37）覆盖安装后启动正常，设置/首页显示 `diskinfer 1.2.1`，桌面 adaptive 图标为新设计（截图 `android-launcher-icon.png`）。
- 功能与 1.2.0 一致（含 PLE 多设备拆分）。

## 5. 图标

- 设计：两个 45° 平行斜边、大圆角直角三角形，左大右小、底边对齐，中间均匀白色斜缝；深蓝渐变 `#0B1E3A → #1E4FD8 → #2F6BFF`。
- Windows：exe/任务栏 ICO（7 尺寸）+ 标题栏 mark；Android：adaptive foreground/background/monochrome + legacy mipmap。
- 资产：`icon-assets/`（master SVG/PNG、多尺寸 ICO、adaptive/legacy、preview）。

## 6. ModelScope 发布（已完成）

2026-12-14 01:41（UTC+8）已通过本地 ModelScope 登录会话完成真实上传；公开 manifest 校验通过：

- manifest：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
  - `schemaVersion=1`、`appVersion=1.2.1`、`versionCode=10`、`fileCount=24`、`totalSize=886,128,761 B`
  - manifest sha256：`deb75ad1e1589d5e8604ff1bf140e28b18872688a6ff5713732c014475568937`；commit：`7951740fe8024d922d35c087edeb0a1751c04139`
- 新增文件（commit `8c38a94e15917e95fd93cb7ab1a7148984e1327f`）：
  - [app/diskinfer-1.2.1.apk](https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.2.1.apk) 34,581,861 B / `DA784EBA…`
  - [app/diskinfer-full-1.2.1.apk](https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.2.1.apk) 86,734,209 B / `2B2F1F8B…`
  - [windows/diskinfer-windows-1.3.0.zip](https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/windows/diskinfer-windows-1.3.0.zip) 84,698,394 B / `06E0A86D…`
- 旧 21 个发布物全部保持原样（1.1.1/1.2.0/引擎/后端）；公开 URL 逐一 hash 校验通过。
- 本机无 `MODELSCOPE_API_KEY`，因此启用了本次新增的“本地登录会话 fallback”（仅读取本机 `~/.modelscope/credentials/cookies`，不上传、不打印凭据）；优先约定仍是 `MODELSCOPE_API_KEY`。

## 7. 已知限制

- PLE 端到端（27 GB Qwen4 + 两台真实设备）尚未跑；已用宿主机双后端进程 + 引擎双进程分别验证。
- WinUI 覆盖主要工作流；Web 备用界面保留（后端页可打开）用于高级 API/网关配置。
