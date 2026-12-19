# Horn AI.Studio

**Horn AI.Studio** 是一个手机本地模型工作台：把磁盘流式推理、llama.cpp、Stable Diffusion、实验性 LoRA 微调和 OpenAI 兼容 API 中继放进同一个 Android App。模型只记录路径、不复制，推理时按需从磁盘读权重，尽量用较小内存跑大模型。

- 版本：**1.1.1**（versionCode 8）
- 包名：`com.hornstudio.diskinfer`（保留原包名，可覆盖升级旧版）
- 显示名：**Horn AI.Studio**
- 引擎二进制随 APK 分发，模型由用户自行下载/导入
- 单 universal APK（arm64-v8a / armeabi-v7a / x86_64），targetSdk 28

> 前身是 diskinfer-android。本版完成品牌改名，并加入「创造」「微调」「API 管理器」三条新链路。

## 截图

| 模型 / 引擎 | 创造（Stable Diffusion） | 微调（LoRA） | API 管理器 |
|---|---|---|---|
| ![首页](docs/screenshots/home.png) | ![创造](docs/screenshots/creation-dev.png) | ![微调](docs/screenshots/finetune-dev.png) | ![API](docs/screenshots/api-manager-dev.png) |
|  | ![创造出图](docs/screenshots/creation-result-dev.png) |  |  |

> 截图来自 MuMu Android 12 x86_64 测试环境；armv7 设备会隐藏「创造」「微调」两个栏目，但保留「集群」协同推理入口。

## 本版新增

### 品牌与导航

- App 显示名、标题栏、关于页统一为 **Horn AI.Studio**，版本 `dev`。
- 底部导航为 **模型 · 对话 · 集群 · 设置**；「画图 / 创造」与「微调」改为**可选后端**，默认不显示，导入对应 zip 后才出现（设置 → 可选引擎）。
- **按需安装 + ABI 检查**：即使导入了可选引擎包，`armeabi-v7a` 设备也不显示「创造」「微调」；`arm64-v8a` / `x86_64` 在安装对应 kind 的包后显示。图像核心仅 arm64：MuMu 这类带 ARM 转译的环境可直接跑通；纯 x86 无 arm64 执行层时会明确显示不可用，不伪造结果。
- 「创造」使用 Material 3 画笔图标。
- 设置关于页加入上游项目署名与 **Attribution-NonCommercial 4.0 International** 许可说明。

### 创造（图像生成 / local-dream 移植）

- 移植 [xororz/local-dream](https://github.com/xororz/local-dream) 的固定模型清单与 native Stable Diffusion 管线：
  - `libcreation_core.so`：local-dream 的 `libstable_diffusion_core.so`，arm64-v8a；
  - MNN CPU 模型所需运行库仍随 APK；QNN NPU / DiT 的运行库和 HTP skel 改为可选引擎包，不再内置；
  - 模型库固定 **21 个内置模型**（SD1.5 CPU/NPU、SDXL、Anima、DiT 等），离线可浏览；
  - 支持 zip 导入、下载、搜索；下载源跟随设置：`HuggingFace` 走原站，`ModelScope` / `hf-mirror` 走 hf-mirror；
  - 生成参数：提示词/反向提示词、步数、CFG、采样器、512/1024 尺寸、种子、结果预览与保存。
- **先加载模型，再进入生成界面**：模型库选好后点「加载模型」，引擎加载完成才显示提示词/参数/生成页；可随时「更换模型」卸载重载。
- **CPU / GPU 选择**：SD1.5 CPU、SDXL MNN 等 MNN 模型会显示计算后端选项；GPU 走 MNN OpenCL（`use_opencl`），失败可切回 CPU。NPU/DiT 不显示该选项。
- 真实出图调用 local-dream 的原生 HTTP 服务（127.0.0.1:18087），不伪造图片；引擎/模型不完整时 UI 明确报错。
- 原生核心只提供 arm64 版本。在 MuMu 的 ARM 转译环境里，应用实际使用的是 `lib/arm64`，已实测可跑通 512×512 出图并保存到相册；纯 x86 且没有 arm64 执行层时，引擎状态会明确显示不可用。
- **极小内存结论**：local-dream 的 MNN CPU 管线是 mmap/权重常驻，不支持 diskinfer 那种节点级磁盘换入；SDXL/Anima 后端有 `--lowram` 分阶段释放，SD1.5 CPU 没有。要真正 diskinfer-like 出图需要改 native 计算图/权重读取，本版未实现，已在文档中列为后续工作。
- 许可：Local Dream 为 **CC BY-NC 4.0**，本移植同样仅限非商业使用；完整 LICENSE/NOTICE 在 `app/src/main/assets/creation/` 与设置关于页。

### 微调（实验性 LoRA）

- 新「微调」栏目：模型选择、数据集选择、学习率、步数、上下文长度、LoRA rank/alpha；高级参数默认折叠。
- 右上角在 **终端 / 曲线** 之间切换；训练进度、step、loss、LR、epoch、耗时和终端日志来自同一状态，自动同步。
- 实时 CPU / 内存 / 磁盘占用，沿用首页设备状态采样。
- 微调后端为**可选安装的 qvac LoRA 训练器**：GGUF 基座 + `.gguf` LoRA；默认不内置，在设置 → 可选引擎导入 finetune 包后「微调」Tab 才出现；不再提供完整 Python/Termux 环境入口。
- **数据集格式**：ChatML JSONL、ShareGPT JSONL、Alpaca JSONL、纯文本；ShareGPT/Alpaca 在启动 qvac 前会自动转换为 ChatML。
- **LoRA 模块多选**：attn_q/k/v/o、ffn_gate/up/down、output 以 chip 多选，取代手写逗号文本。
- **远程分片模型**：设置 → 远程模型（网盘）可挂载 HTTP 直链 / Cloudreve WebDAV 的 manifest；本地只保存 GGUF header 稀疏文件，推理时通过 App 本地代理（带 Basic Auth）或直连按 Range 拉取分片。配套 Python 切片/Range 服务在 `tools/remote/`。
- **网盘 WebView 抓取基础**：设置里可打开内置 WebView，登录网盘/WebDAV 页面后扫描当前页的 manifest/gguf/下载候选链接；只提取页面已呈现的链接，不做登录绕过。选中 `.json` 会直接开始挂载，其他链接复制到剪贴板。
- **内置网盘直链脚本**：WebView 预装 `网盘直链下载助手 6.2.7`（AGPL-3.0，YouXiaoHou）及 jQuery/SweetAlert2/js-md5，并提供 GM_xmlhttpRequest、GM_cookie、剪贴板、菜单等 Android WebView shims；提供百度/阿里/天翼/迅雷/夸克/移动六个快速入口。脚本自身的激活/配置逻辑保持不变，不破解授权。
- **GGUF 白名单**：微调模型选择器只显示 qvac 支持的架构与量化——Qwen3 / Gemma3 / LLaMA / TinyLlama，且仅 F32/F16/Q8_0/Q4_0；其他模型（如 Nanbeige、Q4_K_M、Q6_K）不显示在微调列表中。主模型库仍保留全部 GGUF 供推理。
- 训练后端：qvac 的 `llama-finetune-lora`（arm64 / Adreno Vulkan）及其共享库改为**可选引擎包**，导入后解压到 `files/optional-backends/finetune/<id>/`，探测时自动 chmod +x。MuMu 的 ARM 转译环境也能探测，但 qvac 要求 Vulkan 1.2，训练会失败；Adreno 真机可直接使用。
- 数据集支持 ChatML JSONL / 纯文本；训练日志写入 `files/finetune/runs/<run>/train.log`。
- 可在页面导入 qvac 风格的训练后端 zip 作为高级用法。

### API 管理器

- 从「设置 → API 服务 → API 管理器」进入（也可由后续版本提升为独立入口）。
- 模型来源：
  - **本机 LLM API**：复用当前引擎的 OpenAI 兼容 `/v1`；
  - **外部 API**：填写 base URL（自动补 `/v1`）和 key，拉取 `/v1/models` 后勾选要暴露的模型，也支持手动模型 ID。
- API Key：生成 `sk-xxxxx`、命名、启用/禁用/撤销，状态区分生成中/等待就绪/可用。
- 中继服务：可配置端口，右上角启动/停止；`/v1/models`、`/v1/chat/completions`（含 SSE 流式）按 Bearer sk 鉴权并路由到本机或外部上游。
- 前台服务常驻（已注册 `ApiRelayService`），并提供跳转系统「电池/后台限制」设置的快捷入口。
- 仅绑定 127.0.0.1 时可用 `adb forward` 调试；需要局域网访问可打开 LAN 绑定。

### 兼容与保留功能

- 引擎：**diskinfer** 磁盘流式、**llama.cpp [CPU]**、**llama.cpp [Vulkan]**、**llama.cpp [Snapdragon NPU]**（arm64，Hexagon HTP v73–v85）。
- 模型：GGUF、mmproj 视觉塔；ModelScope / hf-mirror / HuggingFace 推荐与搜索、断点续传下载。
- 对话：SSE 流式、思考折叠、Markdown、图片/文本附件、多会话。
- 设置：模型源、引擎、推理参数、磁盘流式、API 服务、内存预估、系统提示词、字号、关于。
- 新增「外观与行为」：主题跟随系统/浅色/深色、Material You 动态取色、保持屏幕常亮。
- 新增「存储」：清理缓存、清理微调运行日志；不会删除模型、会话或设置。
- MNN Chat 仍明确不并入（原因见旧版记录）。

## targetSdk 28 说明

导入/内置 native 引擎需要从 App 私有目录执行，Android 10+ 对 targetSdk ≥ 29 禁止该行为，所以 targetSdk 固定 28（minSdk 26）。代价：不能上架 Google Play；Android 14+ 可能提示旧版构建。侧载不受影响。

## 构建

```powershell
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
cd F:\Diskinfer\android-client
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease
```

`assembleRelease` 输出单个 `app-release.apk`（universal，三 ABI），复制为 `dist/HornAIStudio-dev-universal.apk`。

## 产物

```
dist/
├── HornAIStudio-dev-universal.apk       (~192.8 MiB, arm64 + armv7 + x86_64)
├── HornAIStudio-dev-x86_64-test.apk    (~144.3 MiB, MuMu/ARM 转译测试用)
└── SHA256SUMS.txt
```

SHA256：`85acc3284a2aa2d7feba16b318a3efce66f346960a0a9d97a2b65dad5c9778d8`

MuMu 请用 x86_64 专用 APK（通用 APK 会被选成 arm64，在 Houdini 下可能段错误）。

手机集群（UDP 发现、加权自动分层、1 主 N 从、native multi-worker chain、三机 smoke）见 [README-CLUSTER.md](README-CLUSTER.md)。

最新集群 APK：

- x86_64 / MuMu：`F:\Diskinfer\releases\android-apk\HornAI-Studio-dev-x86_64.apk`
  SHA256 `7AD4A5DC31CD922ABCF52AC748524EAC3B72620BE3A7CDFA20DCC48967CDD9D8`
- arm64 真机：`F:\Diskinfer\releases\android-apk\HornAI-Studio-dev-arm64.apk`
  SHA256 `4319A0678B513CEF028274B8B0DC47F0C4A5B5FF8133F17BFBAAF876A3746429`

## 实测

### MuMu 12（Android 12，x86_64 / ARM 转译）

| 项目 | 结果 |
|---|---|
| 品牌 / 版本 | 标题栏 `Horn AI.Studio`，`versionName=dev`，`versionCode=5`，可覆盖安装 |
| 底部导航 | 模型 / 对话 / 创造 / 微调 / 设置 五个入口正常；M3 画笔图标显示 |
| diskinfer 流式 | 修复思考关闭时只在结束才显示全部文本：现在 `onDelta` 一律增量刷新、发送时收起 IME、自动滚到新消息；最终在 MuMu 上看到逐 token 增长 |
| diskinfer 层进度 | decode 阶段保持层监控线程；32 MiB arena 下每 token 依次显示第 1..28 层，进度行不再只显示 prefill |
| 远程分片 | Python 切片（固定 32 MiB，20 片）→ Range 服务 → App 挂载 → diskinfer 通过 `LLAMA_DISK_REMOTE_URL` 读取；MuMu 上成功生成，首 token 约 8s |
| 远程代理 | App 本地 IPv4 Range 代理路径已实测：通过代理加载远程 sparse 模型并返回 `/v1/chat/completions`，1 token 约 11.5–13.2s；代理支持 Basic Auth 头转发 |
| WebView 抓链 | 内置 WebView 打开测试页面并扫描到 3 个 manifest/bin 候选链接；选中 `.json` 自动调用挂载 |
| 网盘脚本 | 百度网盘快速入口加载成功；GM shim ready，脚本初始化并出现「设置」按钮；userscript 注入成功 |
| 创造 UI | 21 个内置模型离线列表、下载源切换、zip 导入成功（AnythingV5 CPU，1.2 GiB）；「先加载模型 → 再进入生成页」和 CPU/GPU 选择已验证 |
| 创造 native | **实测成功**：AnythingV5 CPU MNN 模型，512×512、6 步、seed 970257166，耗时 2m26s，生成结果可预览并保存到 `Pictures/Horn AI.Studio/` |
| 微调 | 终端/曲线切换、模型/数据集/参数 UI、进度状态正常；MuMu 上内置训练器解压/探测成功；Alpaca 数据集自动识别并转换为 ChatML；LoRA 模块 chips 已接入 |
| qvac 训练参数 | 在 WSL x86_64 用同源 Linux `llama-finetune-lora` + Qwen3-0.6B Q8_0 + 3 条 ChatML，batch 128、1 epoch 跑通并输出 `adapter.gguf`（8.99 MB）；Android arm64 训练待 Adreno 真机 |
| 微调白名单 | Nanbeige/Q6_K 被过滤，模型列表显示「无可用模型」；白名单只影响微调选择器，主模型库不受影响 |
| 新设置 | 浅色/深色/系统主题切换与动态取色已实测；存储清理和保持屏幕常亮开关已接入 |
| API 管理器 | 外部 mock OpenAI 源拉取模型、勾选暴露、生成 sk 密钥、启动中继全部成功；`/v1/models`、`/v1/chat/completions`（普通 + SSE）经 Bearer 鉴权转发正常，错误 key 返回 401 |
| 原有引擎/对话 | 引擎列表、模型库、设置、设备状态正常 |

### Pixel AVD（Android 17 / x86_64）

x86_64 上导入可选引擎包后同样会显示「画图」「微调」入口用于测试；native 图像核心不可用。

真机 arm64、Android 8 设备、图像真实出图、LoRA 实际训练仍待补测。

## 已知限制

- 没有前台 Service 管理模型下载：App 被杀后下载/推理中断（API 中继已有前台服务）。
- 图像 native 核心仅 arm64；纯 x86 设备无法执行。MuMu 的 ARM 转译层已实测可执行核心并完成出图；不同模拟器版本的转译能力可能不同。
- 创造下载的模型来自 HuggingFace/hf-mirror；ModelScope 仅映射为使用 hf-mirror，不直接抓取 ModelScope 上的 SD 仓库。
- HF 单列表请求最多 20 条；搜索过滤依赖 tags。
- 视觉需要 mmproj 且打开「使用聊天模板」；diskinfer 不支持视觉；一次一张图片 + 一个文本文件。
- 微调训练器改为可选引擎包；用同源 Linux x86_64 二进制验证了命令、数据加载和 adapter 生成。qvac Android 构建要求 Vulkan 1.2：MuMu 的 Vulkan 1.1 会在训练开始时 fatal error，不能作为 Android 训练验证；Adreno 真机仍需补测。
- targetSdk 28 不能上架 Play；LaTeX 未做真排版。

## 目录

```
app/src/main/
  assets/creation/                     local-dream LICENSE/NOTICE、cvtbase、QNN/DiT 运行库
  assets/finetune/qvac-arm64-v1.0.zip  qvac llama-finetune-lora + Vulkan/ggml 库
tools/remote/shard_gguf.py           固定块 GGUF 分片 + manifest
tools/remote/serve_shards.py         HTTP Range 分片服务
  assets/engines/<id>/engine.json
  jniLibs/arm64-v8a/libcreation_core.so
  jniLibs/<abi>/libdiskinfer-engine.so
  jniLibs/<abi>/libllamacpp-engine.so
  java/com/hornstudio/diskinfer/
    optional/                          可选后端安装/校验/卸载 + 动态 Tab 判定
    AppViewModel.kt                    模型/会话/下载/引擎/思考/视觉
    creation/                          local-dream 模型库、下载、导入、native 引擎
    finetune/                          LoRA 配置、数据集、后端探测、运行器
    api/                               API 中继、sk 鉴权、前台 Service
    ui/CreationScreen.kt
    ui/FineTuneScreen.kt
    ui/ApiManagerScreen.kt
docs/
  creation-handoff.md
  finetune-handoff.md
dist/
```

## 许可与署名

- 本项目原有代码：Horn.Studio。
- **Local Dream**：Copyright (c) xororz and contributors，**Attribution-NonCommercial 4.0 International (CC BY-NC 4.0)**。本项目的创造板块包含其移植代码/原生二进制与模型清单，仅限非商业使用；完整许可见 `app/src/main/assets/creation/LICENSE-local-dream.txt`。
- llama.cpp、diskinfer 等引擎遵循各自上游许可。
