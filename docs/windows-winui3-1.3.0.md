# Diskinfer Windows 1.3.0 · WinUI 3 + PLE 多设备拆分

## 1. 这一版做了什么

Windows 桌面端从“Web UI + 浏览器窗口”整体改成 **原生 WinUI 3**（Windows App SDK 1.7 / .NET 8，unpackaged、自包含），并把 Android 1.2.0 上的 **PLE 词表多设备拆分**完整移植到 Windows 集群流程。

- **原生 UI**：NavigationView 壳 + 8 个页面（首页 / 聊天 / 模型 / 远程共享 / 集群 / 日志 / 后端 / 设置），深蓝渐变主题、自定义标题栏、新图标。
- **后端管理页**：显示后端健康状态、Python 版本/PID/平台、配置与日志路径、端口、引擎/Worker 状态；支持健康检查、**一键重启后端**（重建 HTTP 客户端并恢复轮询）、打开配置/日志目录、复制 API 地址、打开 Web 备用界面、查看后端进程输出。
- **免装 Python**：发布包内置 Python 3.12 embeddable 运行时 + 后端源码；`Diskinfer.exe` 启动时自动拉起本地后端（HTTP，默认 127.0.0.1:8765），关闭窗口时结束子进程。
- **PLE 拆分**：Windows 主设备创建协同组后，可在「集群」页勾选「PLE 词表拆分到多设备」并发起协同推理；主设备把 PLE 文件按行等分成 N 份，自己留一份，其余通过现有 HORNSHARD2 传输通道推送给副设备；各引擎用 `LLAMA_DISK_PLE_*` 环境变量按行跨机取数。
- **远程共享 / 集群 / 模型 / 日志 / 设置**：功能与 1.2.0 Web UI 对齐，WinUI 直接调用同一套 Python HTTP API。

## 2. 运行与环境

| 项 | 说明 |
|---|---|
| 系统 | Windows 10 1809+ / Windows 11 x64 |
| 运行时 | 发布包自包含 .NET 8 + Windows App SDK 1.7，无需安装；内置 Python 3.12 |
| 启动 | 双击 `Diskinfer.exe`（或 `启动 Diskinfer.cmd`） |
| 后端 | 自动启动 `runtime\python\python.exe launcher.py --no-window --port 8765`；若 8765 已被正在运行的后端占用则直接复用 |
| 模型 | 首次启动模型目录为 `<安装目录>\models`；在「模型」页导入 GGUF 或在「设置」页修改模型目录 |
| 防火墙 | 远程共享/集群需要在首次询问时允许专用网络访问 |

## 3. WinUI 3 工程

源码：`F:\Diskinfer\windows-app\winui`（Windows 源码现由 `Horn-Studio/diskinfer-desktop` 仓库的 `windows/winui` 维护）。

- `Diskinfer.csproj`：`net8.0-windows10.0.19041.0`、`UseWinUI=true`、`WindowsPackageType=None`（unpackaged）、`WindowsAppSDKSelfContained=true`、`EnableMsixTooling=true`、`Platforms=x64`、`ApplicationIcon=Assets\diskinfer.ico`
- 依赖：`Microsoft.WindowsAppSDK 1.7.260224002`、`Microsoft.Windows.SDK.BuildTools 10.0.26100.7705`
- 结构：
  - `MainWindow.xaml`：NavigationView + 自定义标题栏 + 底部状态栏 + 启动遮罩
  - `Services/BackendHost.cs`：定位 `launcher.py`、优先使用内置 `runtime\python\python.exe`、启动/健康检查/退出清理
  - `Services/BackendClient.cs`：`/api/*` HTTP 客户端 + `/api/chat/stream` SSE 流式解析
  - `Models/ApiModels.cs`：state/config/cluster/remote/worker 响应模型（含 `ple_*` 字段）
  - `Views/HomePage|ChatPage|ModelsPage|RemotePage|ClusterPage|LogsPage|SettingsPage`
- 构建（本机 .NET SDK 8.0.428，用户级安装）：
  ```powershell
  $dotnet = "C:\Users\Horn.Studio\.dotnet\dotnet.exe"
  cd F:\Diskinfer\windows-app\winui
  & $dotnet build -c Release
  & $dotnet publish -c Release -r win-x64 --self-contained true -o dist
  ```
- 构建机不需要 Visual Studio UWP workload；`EnableMsixTooling=true` 让 PRI 走 NuGet 的 `Microsoft.Windows.SDK.BuildTools.MSIX`，应用仍是 unpackaged。

## 4. 发布包

`F:\Diskinfer\releases\windows-dist\Diskinfer-Windows-1.3.0.zip`

| 项 | 值 |
|---|---|
| 大小 | 84,698,394 B |
| SHA256 | `06E0A86DCFB906A23B028932CF53B68018772338610617FF53ED6181D35727B5` |
| 内容 | WinUI 3 自包含输出（含 .NET 8/WinAppSDK） + `runtime\python`（3.12.10 embeddable） + `app/`、`web/`、`lang/`、`launcher.py` + `engine\disktui.exe`（1.3.0，含 PLE） |

解压即用；首次运行生成 `config.json`（模型目录默认 `<安装目录>\models`）与 `logs/`。

ModelScope 发布（2026-12-14，已公开）：

- `https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/windows/diskinfer-windows-1.3.0.zip`
- Android 1.2.1：`.../app/diskinfer-1.2.1.apk`、`.../app/diskinfer-full-1.2.1.apk`
- manifest：`.../manifest.json`（appVersion 1.2.1 / versionCode 10；sha256 `deb75ad1e1589d5e8604ff1bf140e28b18872688a6ff5713732c014475568937`）


## 5. Windows 端 PLE 实现

### 5.1 新增模块 `app/ple_split.py`

- `PleLayout`：解析 GGUF 头（`n_tensors` / `n_kv`），定位 PLE 张量、`header_len`、`data_offset`、`total_rows`、`row_bytes`、文件大小。Qwen4 35B A3B 实测：`header_len=192`、`data_offset=192`、`total_rows=160,003,584`、`row_bytes=72`。
- `slice_plan(layout, start, end)`：生成“头部 + 本段行数据”的稀疏切片布局；`create_slice` 在 NTFS 上用 `FSCTL_SET_SPARSE` 创建稀疏文件，只真实写头部与本段行（不复制整文件）。
- `ple_env(index, count, serve_port, servers, slice_path)`：输出
  - `LLAMA_DISK_PLE_SPLIT=<i>/<N>`
  - `LLAMA_DISK_PLE_SERVE=<port>`（行服务端口，主设备开始 `39800 + index`）
  - `LLAMA_DISK_PLE_SERVERS=<idx>@<ip>:<port>,...`（含 `i@self`）
  - `LLAMA_DISK_PLE_LOCAL_ROWS=<start>,<end>`
  - `LLAMA_DISK_EXTRA_SHARDS=<slice_path>`
  - `LLAMA_MODEL_EXPLICIT_SPLITS=1`

### 5.2 集群流程（`app/cluster.py`）

1. 主设备 `start_inference(total_layers, ple_model=...)` → `prepare_ple()`：
   - 定位选中模型的 PLE 分片（`find_ple_file`），按集群设备数 N 等分行区间；
   - 在主设备 `model_dir/cluster-models/ple-slices/ple-slice-0-of-N.gguf` 创建本机稀疏切片；
   - 通过现有 `_send_shard`（HORNSHARD2 单 socket 稀疏传输）把 `ple-slice-<i>-of-N.gguf` 推给每个副设备，并在 `ple` 命令负载里附带 `index/count/servePort/servers/rows`；
   - 副设备接收端识别 `ple-slice-` 文件名，等待切片落盘（≤300 s），再用 `ple_env` 启动 worker 引擎；
   - 主设备引擎用 `ple_env` 启动并连接副设备。
2. 各设备 PLE 服务端口：`39800 + index`；server 列表用 `本机局域网 IPv4`，本机项写 `i@self`。
   - 每台 Windows 副设备在 join 时额外声明 `enginePort`（独立空闲端口，例如 4549），主设备启动 worker 引擎时使用该端口，并把链表 `nextPort` 指向下一台的 `enginePort`。这样 **同一台 Windows 上可以同时跑主/副两个引擎进程**（宿主机多进程验证），也不再和主设备后端的控制端口冲突；Android 副设备不声明 `enginePort` 时回退到旧行为（控制端口）。
3. 状态字段：`ple_enabled/ple_index/ple_count/ple_serve_port/ple_servers/ple_message/ple_error/ple_local_start/ple_local_end/ple_local_slice/ple_received_slice`，Web UI 与 WinUI 都直接显示。
4. 非 PLE 流程零改动（`ple=false` 时行为与 1.2.0 完全一致）。

### 5.3 引擎

Windows 引擎替换为同一 fork 的 **静态 PLE 版** `llama-diskui.exe`（版本 1.3.0，5,620,736 B），已冒烟测试（Qwen3.5-0.8B MoE 加载 + 对话正常）。`engine/disktui.exe` 同步更新，旧版备份为 `disktui.exe.bak-20261121`。

### 5.4 验证

| 验证 | 结果 |
|---|---|
| Host 引擎 PLE 基线 vs 拆分 | 同 prompt greedy 输出 **逐字节一致**；负向请求返回 HTTP 500（不会静默算错） |
| Windows PLE 编排（Python 集成测试，合成 PLE 模型） | 稀疏切片创建成功；通过集群通道传送到副设备；副设备切片行字节与主设备一致；主/副引擎环境变量分别为 `0/2`、`1/2`；PLE servers `0@192.168.1.10:39800,1@127.0.0.1:39801`；`LLAMA_DISK_EXTRA_SHARDS` 正确 |
| `parse_ple` 真实 Qwen4 PLE | `header_len=192, data_offset=192, total_rows=160003584, row_bytes=72` |
| **宿主机双后端进程 PLE 联调（2026-12-14）** | 两个独立 backend 进程（8801 主 / 8802 副，控制口 4349）通过 TCP join；主设备 `ple=true` 下发后：master `0/2`、row 0..499、serve 39800；worker `1/2`、row 500..999、serve 39801、收到 `ple-slice-1-of-2.gguf`（72192 B）；稀疏切片 header + 本地行区间与原始 PLE 分片**逐字节一致**（各 36000 B）；worker 引擎端口 4549 与主控制口 4349 分离，worker 日志含完整 `LLAMA_DISK_PLE_*`/`LLAMA_DISK_EXTRA_SHARDS` 环境；证据 `docs/ple-two-process-result.json` |
| WinUI 端到端 | 启动后端 → 加载 Qwen3.5-0.8B MoE → 发送消息 → 流式返回；集群页创建主设备、勾选 PLE 开关均通过 UI 自动化验证 |
| 后端管理页 | UI 自动化实测健康检查、重启后端（PID 变化并自动恢复）、打开目录、复制地址均正常 |
| 打包发布 | ZIP 解压到空目录启动成功，内置 Python 自动拉起后端 |

**已知限制**：宿主机双后端进程已用合成 PLE 模型完成集群/切片/引擎端口/环境变量联调，但**尚未用两台真机 + 27 GB Qwen4 做端到端 PLE 推理**（引擎层正确性已在宿主机双进程逐字节验证）。Android↔Windows 混合集群的 PLE 协议字段保持向后兼容（Android 侧无 `enginePort`/`ple` 字段时按旧流程）。

## 6. 图标

- 设计：两个 45° 斜边平行的圆角直角三角形，左大右小、底边对齐，中间留均匀白色斜缝（负空间呈 Z/闪电形）；所有角为圆弧（大圆角，半径=短边 9%）；深蓝对角渐变 `#0B1E3A → #1E4FD8 → #2F6BFF`。
- 资产（两处镜像）：
  - `F:\Diskinfer\windows-app\icon-assets\` / `H:\Diskinfer-Release-20261128\icon-assets\`
  - Windows：`windows\diskinfer.ico`（透明渐变 mark，7 尺寸）、`windows\diskinfer-dark.ico`（深蓝方圆形底+白 mark）
  - master：`master\diskinfer-icon-master-1024.png/.svg`、`master\diskinfer-icon-squircle-dark-1024.png`
  - Android：`android\mipmap-*`、`android\adaptive-density\mipmap-*`、`mipmap-anydpi-v26\ic_launcher.xml`
- 接入：
  - WinUI：`<ApplicationIcon>Assets\diskinfer.ico</ApplicationIcon>` + `AppWindow.SetIcon(...)` + 标题栏 `Assets\diskinfer-mark.png`
  - Android：mipmap 目录 + `mipmap-anydpi-v26/ic_launcher.xml`（minSdk 26 走 adaptive）

## 7. 相关文件

- WinUI 源码：`F:\Diskinfer\windows-app\winui`（归档：`Horn-Studio/diskinfer-desktop` 的 `windows/winui`）
- Python 后端：`F:\Diskinfer\windows-app\app`（归档：`Horn-Studio/diskinfer-desktop` 的 `windows/app`）
- 打包脚本/说明：`F:\Diskinfer\windows-app\docs\package-windows-1.3.0.md`
- 截图：`docs\winui-final-home.png`、`docs\winui-final-cluster.png`、`docs\winui-remote-qr.png`、`docs\winui-backend.png`
- 宿主机双进程 PLE 证据：`docs\ple-two-process-result.json`、`logs\ple-two-process\result.json`
