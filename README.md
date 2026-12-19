# diskinfer-android - 在边缘Android设备上运行超大参数GGUF语言模型

<div align="center">
  <a href="README.md">中文</a> | <a href="README_EN.md">English</a>
</div>

<div align="center">
  <img src="docs/screenshots/home-1.1.0-zh.png" width="32%" alt="主界面" />
  <img src="docs/screenshots/chat-1.1.0-zh.png" width="32%" alt="对话界面" />
  <img src="docs/screenshots/cluster-1.1.0-zh.png" width="32%" alt="集群界面" />
</div>


diskinfer由llama.cpp修改，通过使用arena对磁盘权重进行交换来计算，使模型流式加载，从而实现在低RAM设备上运行比自身RAM大得多的模型。diskinfer 推理模型时，权重全程留在硬盘，不依靠系统的 swap 和 mmap，推理时按计算图节点把张量读进一块固定大小的内存 arena，用完即按 LRU 换出。代价是每个 token 都要把模型读一遍，运行速度基本正比于磁盘读速度。正因如此，设备可运行的最大模型取决于该模型的最大单张量/层大小。

**模型与发布包下载**：ModelScope 仓库 [HornStudio/diskinfer-engine](https://www.modelscope.cn/models/HornStudio/diskinfer-engine)（含模型、Android APK、引擎/后端包与 Windows 发布包）。

---
**1.1.0版本已发布！本次是一次重大更新**：
🌟不再需要termux（在源码中仍有tui痕迹，但不再将作为release）！它成为了你手机的AI Studio，仅需安装一个apk，像普通应用一样安装即可体验硬盘燃烧的快感（？

🌟流水线并行推理！现在你可以将你的所有老设备拿出来安装diskinfer，然后在同一个WLAN环境（甚至可以通过frp实现远程）下，主机会自动拆分模型（也提供手动选项）并分发给从机，然后进行推理，在多并发下有优势，单并发也可以提供更多内存，如果你拥有足够多的设备且性能不是极其弱的，则可以调整arena到一个大值来全部卸载到RAM，此时速度将会有明显提升且得到充分利用

🌟入门级体验！本应用提供了一个极其简单的运行流程，提供了一个完整的模型下载入口，类似LM Studio的下载逻辑，简单快捷

🌟Stable diffusion（基于LocalDream，正在尝试实现流式加载画图）和微调（基于qvac，正在尝试实现流式卸载微调）模块现已可用！支持Gemma3，Qwen3，Llama架构，挑战在手机上炼丹。

🌟可自定义的后端！我们定制了一种zip后端打包方式，可以更新内部引擎或添加，release中提供了很多原apk不曾有的后端，可以自行添加，diskinfer后端引擎更新也将通过这个。

🌟我们部分移植了NewAPI，现在你的老手机可以当做中转站了，但功能仍有残缺，更多功能请使用NewAPI原版或Windows版diskinfer

🌟更加自定义化的设置！敬请探索，也埋了很多小巧思哇……

## 支持的设备

- `arm64-v8a`
- `armeabi-v7a`（注意，此版本安装后状态栏中的微调和创作会消失，因为无法运行且难以适配）
- `x86_64`（注意，此版本虽然出现了微调和创作，但仍不可用，哪怕拥有转译层也是不行的）
- 安卓版本要求`8.1.0`及以上

## 关于后端

Universal APK 只内置两个推理后端

1. **diskinfer**：磁盘流式 fork，支持 arena、MoE 快速路径、层进度和集群参数。
2. **llama.cpp**：原版 CPU `llama-server`，用于常规内存内推理。

Vulkan / Snapdragon NPU 等可选引擎不再塞进通用 APK，而是作为独立 zip 引擎包分发。

## 主要功能

- 本地 GGUF 模型导入、扫描、搜索、下载和远程 Range 模型挂载
- Android 风格对话：Markdown、代码块、思考过程、token / 速度 / 首 token 指标、会话历史、附件和停止生成
- Android 集群：发现、主/从切换、完整模型与分片分发、分层链路、worker 监视器
- armv7a 集群入口与原生集群参数
- OpenAI / Anthropic 兼容 API 中继与 API Key 管理
- 引擎包导入、删除与 ABI 显示
- 外部 JSON 语言包：简体中文、English、繁體中文
- Material 3 设计的AI Studio

## 上游同步

- 基线：`ggml-org/llama.cpp` master `16f090f92c0e2ac6dfddcaf93589a9b158c598c7`
- CMake 版本：`1.1.0-dev`
- fork 补丁：`patch/disk-stream-master-16f090f.patch`
## 构建 App

需要 JDK 17、Android SDK 37、Gradle wrapper。仓库已包含 `gradlew`。

```powershell
cd diskinfer-android
.\gradlew.bat assembleRelease
```

输出：

```text
app/build/outputs/apk/release/app-release.apk
```

默认构建三个 ABI 的 universal APK。可选参数：

```powershell
.\gradlew.bat assembleRelease -Parm64Only
.\gradlew.bat assembleRelease -Parm32Only
.\gradlew.bat assembleRelease -Px86Only
```

## 构建内置引擎

App 的 `.so` 实际是静态 Android ELF 可执行文件，只是改名为 `.so`，让 Android 提取到 `nativeLibraryDir`。

```powershell
pwsh -File build/build-android-app-engines.ps1 -Mode all `
  -UpstreamSource H:\src\llama.cpp `
  -OutputRoot build\out\app-engines
```

- `diskinfer`：从 `src/llama.cpp-fork` 构建 `llama-diskui`
- `llamacpp`：从干净的上游 checkout 构建 `llama-server`
- 输出：`build/out/app-engines/<abi>/libdiskinfer-engine.so` 与 `libllamacpp-engine.so`

构建脚本不会生成 TUI release zip。

## 引擎 zip 包

把构建输出打包成 App 可导入的格式：

```powershell
python build/package-app-engine-zips.py `
  --binaries build/out/app-engines `
  --output build/out/engine-packs
```

产物：

- `diskinfer-engine.zip`
- `llamacpp-engine.zip`
- `diskinfer-llamacpp-engines.zip`（上述两个包 + SHA-256）

每个引擎 zip 的结构：

```text
engine.json
bin/arm64-v8a/engine
bin/armeabi-v7a/engine
bin/x86_64/engine
```

在 App 的 **设置 → Engine pack** 中导入内层 zip。

## Native TUI / Termux 工具链

仓库原有内容全部保留：

- `src/llama.cpp-fork`
- `src/PATCHES.md`
- `src/UPSTREAM.txt`
- `device/`
- `build/build-android.ps1`
- `build/build-android.sh`
- `build/package-android.sh`
- `build/release/`

它们仍可独立构建 `disktui`、`diskrun`、`llama-completion` 和 Termux/adb 安装包。本次交付只不再附带新的 TUI zip，App release 与 native TUI 源码并不互相替代。


## License

仓库原生代码沿用 [LICENSE](LICENSE)。llama.cpp / ggml 为 MIT；外部模块与模型权重分别遵循其上游许可。
