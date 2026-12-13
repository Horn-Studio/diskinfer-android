# diskinfer · Windows（WinUI 3，1.3.0）

Windows 桌面端，和 Android 客户端共用同一个磁盘流式引擎与集群协议；支持：
本地推理、模型管理、局域网远程共享（给 Android 流式拉模型）、多设备集群、PLE 词表拆分、日志、设置。

- **UI：原生 WinUI 3**（Windows App SDK 1.7 / .NET 8，unpackaged 自包含），深蓝渐变主题，NavigationView 七页。
- **启动：双击 `Diskinfer.exe`**。发布包内置 Python 3.12 运行时和后端，不需要单独装 Python；窗口关闭时自动结束后端。
- **截图**：[首页](winui/docs/winui-main.png) · [集群/PLE](winui/docs/winui-cluster2.png) · [打包版首页](winui/docs/winui-packaged-home.png)
- **发布包**：`F:\Diskinfer\releases\windows-dist\Diskinfer-Windows-1.3.0.zip`（84,698,144 B，SHA256 `56D4D3B8D3B10C8EFF98EA6277FDA068C99EF6124EB5626F8395C511C9893B11`）
- **详细文档**：[docs/windows-winui3-1.3.0.md](docs/windows-winui3-1.3.0.md) · [打包步骤](docs/package-windows-1.3.0.md)

## 快速使用

1. 解压发布包，双击 `Diskinfer.exe`。
2. 「模型」页 → 导入 GGUF（或把模型放进 `models\` 后点「扫描」）→ 设为当前 → 加载。
3. 「聊天」页直接对话；「远程共享」页把模型共享给同 Wi-Fi 的 Android；「集群」页组网，主设备可勾选「PLE 词表拆分到多设备」。
4. 「设置」页可改模型目录、引擎路径、上下文/线程/内存池、端口等。

## 开发构建

```powershell
$dotnet = "C:\Users\Horn.Studio\.dotnet\dotnet.exe"
cd F:\Diskinfer\windows-app\winui
& $dotnet build -c Release      # bin\x64\Release\net8.0-windows10.0.19041.0\win-x64\Diskinfer.exe
& $dotnet publish -c Release -r win-x64 --self-contained true -o dist
```

- 构建机：.NET 8 SDK + NuGet，无需 Visual Studio UWP workload（csproj 里 `EnableMsixTooling=true`）。
- 运行开发版时，`BackendHost` 会向上查找 `launcher.py` 所在目录作为后端根；也可以设置 `DISKINFER_WIN_ROOT`、`DISKINFER_PYTHON`。
- 后端 Python API 与 Web UI 仍然保留，`launcher.py`（不带 `--no-window`）可以单独启动浏览器版。

---

# 旧版 Web UI 说明（保留）

Windows counterpart of the Android **diskinfer** client. It uses the same
diskinfer native engine and the same cluster protocol, so Android and Windows
devices can be mixed as master/worker in any combination.

## 截图

![模型页](docs/windows-models.png)

![Android 风格对话页](docs/windows-chat.png)

![设置页](docs/windows-settings.png)

![API / New API](docs/windows-api.png)

![远程连接](docs/windows-remote.png)

![终端](docs/windows-terminal.png)

![English UI](docs/windows-en.png)

![繁體中文](docs/windows-zhtw.png)

## 对话页（Android 风格）

- 左侧会话历史，中栏 Android 式消息气泡
- 用户消息靠右主色气泡；助手消息靠左 surface 气泡
- Markdown：标题、粗体/斜体、列表、引用、表格、代码块（带复制按钮）
- 思考过程可折叠；展示 token 数、耗时、s/token、首 token
- 附件文件内容、复制、重新生成、停止、空状态快捷提问
- 右侧运行状态 / 层进度 / 生成参数

## 远程连接（PC → Android）

把 PC 上的 GGUF 通过局域网 HTTP Range 流式提供给 Android，替代旧的
“网络流式下载模型 / 远程挂载”逻辑；支持 llama.cpp 多分片 GGUF 自动识别、
单文件安全拆片、可选 Token、二维码与 PC 端文件选择框。

- 页面：侧栏「远程连接」
- 协议：`GET /api/remote/models`、`POST /api/remote/add|split|start|stop`、
  `GET /api/remote/manifest/<id>`、`GET|HEAD /api/remote/model/<id>/<shardIndex>`
- Android：模型 → 添加模型 → 从 DiscInfer 桌面端获取 → 填 PC 的局域网 IP（自动扫描）
- 完整协议、字段语义与实测记录见 [docs/remote-connection.md](docs/remote-connection.md)

## 界面细节

- MD3 导航栏、圆角卡片、tonal surfaces、状态胶囊、开关、选择框
- 自动跟随 Windows 深浅色与强调色，设置页可切自动/浅色/深色
- 模型页统计条与高级筛选、终端只读日志、设置页快捷操作

## 新版界面

- 左侧无品牌字母/标题，固定 8 项：模型 / 对话 / 集群 / 远程连接 / API / 模型市场 / 终端 / 设置
- 深浅色默认跟随 Windows，可在自动/浅色/深色之间切换；主色从 Windows 强调色生成 M3 tonal palette
- 界面语言：简体中文（默认）/ English / 繁體中文（台灣），资源包在 `web/lang/`
- 页面高级选项折叠显示，默认值保持旧版行为
- 终端页只读：引擎/集群/API 事件流与指标，不开放任意命令执行
- 模型市场接 ModelScope；HuggingFace 在部分网络不可达时会提示失败
- API 页内置官方 New API 网关管理（渠道 / Token / OpenAI / Anthropic / 分发），不暴露 New API 网页控制台

## 启动

```bat
start.cmd
```

默认行为：

- 启动本地 Web 服务：`http://127.0.0.1:8765`
- 打开一个 PySide6 WebEngine 桌面窗口
- 当前终端/控制台常驻显示日志（关闭窗口会停止应用）

只开浏览器：

```bat
start.cmd --browser
```

只启动服务、不打开窗口：

```bat
python launcher.py --no-window
```

浏览器也可以直接打开 `http://127.0.0.1:8765`。

## 功能

| 页面 | 功能 |
|---|---|
| 模型 | 扫描/导入/选择/加载 GGUF，显示架构、层数、大小 |
| 对话 | 流式聊天、Markdown、思考折叠、本地会话历史、停止生成 |
| 集群 | UDP 3249 发现、TCP 3249 组网、Android/Windows 任意主从、加权分层、模型分发、worker 监视器 |
| 远程连接 | 把 PC 上的 GGUF 通过局域网 HTTP Range 流式提供给 Android；分片自动识别、可选 Token、二维码、单文件安全拆片 |
| API | OpenAI 兼容 `/v1/models`、`/v1/chat/completions`，可配 Key/局域网 |
| 设置 | 模型目录、引擎路径、上下文、批大小、线程、arena、温度、系统提示词 |
| 创造/微调 | Windows 版暂时隐藏；Windows 已有自己的画图和训练工具 |

## 配置

首次启动会生成：

```text
F:\Diskinfer\windows-app\config.json
```

默认模型目录：

```text
F:\Diskinfer\models
```

可以在「设置」里改；保存后写入配置文件。模型不会复制到应用目录。

## Native 引擎

Windows 引擎从统一源码构建：

```powershell
& F:\Diskinfer\native-windows\build\build-windows.ps1 `
    -Source F:\Diskinfer\src\llama.cpp-fork `
    -BuildDir F:\Diskinfer\windows-app\engine-build `
    -OutDir F:\Diskinfer\windows-app\engine `
    -Targets llama-diskui -Jobs 12
```

产物：

```text
F:\Diskinfer\windows-app\engine\disktui.exe
```

它同时支持：

- 本地 `--api-only` OpenAI API；
- `--cluster-master host:port --cluster-split N`；
- `--cluster-worker port --cluster-start A --cluster-end B --cluster-next host:port`。

## 跨平台集群

控制协议和 Android 完全一致：

- UDP 3249：`horn-discover` / `horn-offer`；
- TCP 3249：join、welcome、heartbeat、command；
- TCP 3250：`HORNFILE2` / `HORNSHARD2` 模型传输；
- 命令字段：`action/port/split/start/end/nextHost/nextPort`。

已经实测：

- Windows 主设备 + Android 从设备：Windows 端聊天，Android worker 负责 `0..20` 层，返回 `Hello!`；
- Android 主设备 + Windows 从设备：Windows worker 负责 `0..20` 层，Android 主设备 API 返回 `Hello!`，Windows worker 日志显示 token 计数；
- 完整 GGUF 双向：Android→Windows 532,517,120 bytes、Windows→Android 532,517,120 bytes，均完成 SHA-256 校验；
- 按层稀疏分片双向：Android→Windows `Qwen3.5-...-prefix-10.gguf`（347 MiB 实际数据），Windows→Android `HORNSHARD2` 迷你模型校验通过；
- UDP 发现双向：Android 能发现 Windows 主设备，Windows 也能发现 Android 主设备。

## 依赖

- Python 3.10+
- PySide6（桌面窗口；没有也能用 `--browser`）
- 无 FastAPI/Flask 依赖，使用 Python 标准库 HTTP/SSE

```powershell
python -m pip install -r requirements.txt
```

## 已知限制 / 下一步

- 创造、微调在 Windows 端已彻底移除（按用户要求）；
- New API 官方二进制 v0.9.10 已放在 `gateway\new-api.exe`（约 43 MB，源码构建；Web 控制台为占位页）；如缺失可运行 `gateway\download-newapi.ps1`；
- 内置 New API v0.9.10（Windows x64，来自官方 tag 源码构建；Web 控制台替换为占位页，不暴露）；
- 已实测：网关初始化、管理员登录、渠道创建、Token 创建、`/v1/models`、`/v1/chat/completions`、`/v1/messages`，以及 `horn-local` 渠道转发到本机 diskinfer 引擎；
- 首次进入 API 页请点「初始化/登录」，再点「同步本地引擎渠道」；默认建议开启「自用模式」以免模型倍率拦截；
- 模型市场目前完整实现 ModelScope 搜索/文件选择/断点续传；HuggingFace 需要可访问网络；
- 高级参数中 seed / 重复惩罚目前只是透传字段，引擎未实现时会被忽略；
- 语言包覆盖静态 UI 和常用状态；少量动态拼接文案仍会回退中文；
- 按层稀疏分片目前是 **前缀 0..N**；Windows 作为多 worker 主设备时，每台 worker 收到同一份 `0..masterSplit` 分片，还没做每台 worker 的独立区间分片；
- Windows worker 需要本机已有模型，或先由主设备分发并自动选中；
- 还没有做 Windows 到 Windows 的双机实测；
- API 的局域网绑定修改后需要重启应用；
- 远程连接一次只共享一个模型；默认端口 8765 被占用/与 Web UI 相同时自动顺延，
  Android 必须以接口返回的端口为准；跨真机 Android 的局域网访问需先放行 Windows 防火墙（本机已实测通过）；
- 远程拆片会复制一份模型数据到新目录（每片保留完整 GGUF 元数据），需要足够磁盘空间。

