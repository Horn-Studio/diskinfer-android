# 微调「132 报错」根因与修复

日期：2026-12-12
涉及版本：完整版（含 qvac 微调模块）APK；内置后端 `assets/finetune/qvac-arm64-v1.0.zip`
（`llama-finetune-lora` + `libggml-cpu.so` 等 6 个文件，来自 qvac-fabric-llm-finetune v1.0）

## 1. 现象

用户反馈开始 LoRA 微调后进程直接退出，终端显示 `exit=132`，没有任何有用日志。

`132 = 128 + 4`，即进程被 **SIGILL（非法指令）** 终止。这不是参数错误、显存不足或文件缺失，
而是 CPU 执行了当前设备不支持的指令。

## 2. 根因（二进制取证）

用 NDK r27d 的 `llvm-objdump` 反汇编内置后端：

| 二进制 | 发现的指令 | 需要的 ARM 架构特性 |
|---|---|---|
| `libggml-cpu.so` | `smmla` ×276 | **i8mm（ARMv8.6）** |
| `libggml-cpu.so` | `sdot` ×634 | **dotprod（ARMv8.2）** |
| `libggml-cpu.so` | `fmla .8h` / `fadd .8h` | **fp16 向量运算（ARMv8.2）** |
| `libllama.so` / `llama-finetune-lora` | `ldadd` / `cas` | **LSE 原子指令（ARMv8.1）** |

也就是说这个 qvac 后端是在「较新 arm64 + i8mm」的编译目标上构建的，**没有做运行时指令集分发/回退**。
在缺少 i8mm（例如 Cortex-A76/A77/A78、很多 2019–2021 中端机）或缺少 dotprod 的 CPU 上，
只要执行到对应 kernel 就会 SIGILL → exit 132。

qvac 官方要求是 Android 12+ / arm64 / Vulkan（Adreno/Mali），但**没有在文档里写明 CPU 需要
i8mm/dotprod/fp16/LSE**，所以大量「系统版本够、Vulkan 也有」的机器仍然会 132。

## 3. 修复（完整版客户端）

新增 `finetune/CpuFeatures.kt`：

- 读取 `/proc/cpuinfo` 的 `Features`/`flags`，解析 `asimddp / i8mm / asimdhp / fphp / lse`；
- `CpuFeatures.read()` 给出 ABI、CPU 特性、缺失的 qvac 依赖；
- `isIllegalInstructionExit(code)` 识别 132（128+4）。

`FineTuneBackend.probeUncached()`：

- 后端检查列表里始终显示一行 `CPU：ABI ... · CPU 特性：...`，方便用户/客服定位；
- 找到内置 `llama-finetune-lora` 时，如果设备是 arm64 但缺少上述特性，**直接判为不可用**，
  理由写明「内置 qvac 训练后端与当前 CPU 不兼容：…」，不再让用户等到训练开始才 132 崩溃。

`FineTuneController.handleExit()`：

- 如果训练进程以 132/SIGILL 退出，状态改为「训练后端非法指令退出（SIGILL / code 132）」；
- 终端里追加一段可操作的中文说明（CPU 特性、原因、换新设备或导入兼容后端），
  不再只显示「退出码 132，详见日志」。

## 4. 验证

- `F:\Diskinfer\android-client` 编译通过，生成完整版 APK（约 193 MB，含 creation/finetune 资产）。
- 由于手头没有真实 arm64 手机，且 x86_64 模拟器不能执行 arm64 后端，**132 路径本身无法在本机复现**；
  但根因（二进制含 i8mm/dotprod/LSE 指令）是静态取证确定的，CPU 检查逻辑可在任何设备上验证。
- 建议：找一台缺 i8mm 的真机（如 Cortex-A76/A77 平台）安装新 APK，确认训练页显示
  「内置 qvac 训练后端与当前 CPU 不兼容」而不是崩溃。

## 5. 后续建议（真正的兼容修复）

要覆盖老设备，需要**便携版训练后端**：

- 用 qvac 源码（`tetherto/qvac-fabric-llm.cpp`）交叉编译 arm64，设置
  `GGML_CPU_ARM_ARCH=armv8-a`、关闭 `GGML_CPU_ALL_VARIANTS`（不生成 i8mm/dotprod 专用 kernel），
  或者保留 variants 但让运行时正确 dispatch；
- 只保留 CPU 后端（Vulkan 后端对驱动版本要求更高，老设备本来也没有 Vulkan 1.2）；
- 产出 `finetune-backend-arm64-cpu-portable.zip`，走现有「导入训练后端」入口。
- 本次因网络无法访问 GitHub（git 连接被重置），未能拉取 qvac 源码构建；代码层面已把
  「CPU 不兼容」变成明确提示，并保留导入兼容后端的入口。

## 6. 产物

- 完整版 APK：`F:\Diskinfer\android-client\app\build\outputs\apk\release\app-release.apk`
- 改动的源码：
  - `finetune/CpuFeatures.kt`（新增）
  - `finetune/FineTuneBackend.kt`
  - `finetune/FineTuneController.kt`
- 取证文件：`verify-finetune-132/llama-finetune-lora.elf`（内置训练二进制原样拷贝）
