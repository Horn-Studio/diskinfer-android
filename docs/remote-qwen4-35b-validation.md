# Qwen4 35B 远程加载/推理验证（模拟器 ↔ Windows 桌面端）

日期：2026-12-13
环境：emulator-5556（Pixel_10_API_37，x86_64，4 GB RAM，Android 17）↔ Windows 宿主
模型：Qwen4-35B-A3B-UD-Q2_K_XL（2 分片，27,681,796,384 B，qwen4exp）
桌面端：DiscInfer Windows「远程连接」共享，Range 服务 0.0.0.0:8792

## 结果

- **扫描**：Android「添加模型 → 从 DiscInfer 桌面端获取」填 `10.0.2.2:8792`，检测到
  `Qwen4-35B-A3B · qwen4exp · 15.05 GB · 2 片`。
- **挂载**：每个分片只建稀疏文件（总逻辑大小 27.68 GB，实际只写入 32 MiB header ×2），
  `已添加 Qwen4-35B-A3B (远程)`。
- **加载**：点「加载模型」→ 出现热专家缓存/固定权重缓存两个向导（默认 32 MB / 256 MB，
  模拟器 4 GB RAM 档位）→ 开始加载 → **15 秒内「引擎已就绪」**（内存池自动 384 MiB，
  固定权重缓存 256 MB 从远程读取）。
- **推理（完整跑通并生成 token）**：对话发送 `Hello` 后：
  - 74.9 s：预填充 1/13，计算到 30/40 层
  - 137.1 s：5/13，16/40 层
  - 199.3 s：9/13，39/39 层
  - 323.8 s：13/13，10/40 层
  - **385.8 s：生成中 1 token（第 13/40 层）**，随后对话气泡出现生成的 `Hi`。
  - 截图：`verify-remote-qwen4/qwen4-remote-first-token.png`
  即远程 35B 在模拟器上完整走通「加载 → 预填充 → 生成第一个 token」；瓶颈是模拟器
  10.0.2.2 NAT 带宽（约 20–30 s/token 预填充/解码），真机 Wi-Fi/千兆局域网会快数倍，
  但 35B 每 token 读 ~2.6 GB，仍不适合长对话。
- 期间 App 无崩溃，引擎进程稳定；截图：
  `verify-remote-qwen4/qwen4-remote-generating.png`、`qwen4-remote-progress.png`。

## 结论

- 用户最初的「手机不存 27 GB 模型，从 PC 流式加载/推理」目标**已实现**：
  桌面端共享 + Android 远程挂载 + Range keep-alive 代理 + 引擎远程读，35B 可加载并开始推理。
- 远程推理的瓶颈是网络带宽而不是磁盘/引擎；适合试玩、短问答、验证模型；
  日常使用建议本地文件或小模型。
- 本轮同时把远程数据通路做了 keep-alive（桌面端 HTTP 长连接、代理上游连接池、
  引擎每线程/每分片 socket 复用）和大 Range 并行（4 路），0.8B 远程预填充从
  约 50 s/token 降到约 4 s/token（模拟器 NAT 下）。

## 复现

1. Windows：`cd F:\Diskinfer\windows-app && python launcher.py --no-window --port 8790`
   → 浏览器打开 `http://127.0.0.1:8790` → 远程连接 → 选择 Qwen4 第一分片 → 端口 8792 → 开始。
2. Android：安装主 App → 添加模型 → 从 DiscInfer 桌面端获取 → `10.0.2.2:8792`（模拟器）
   或 PC 局域网 IP（真机）→ 搜索 → 添加 → 加载模型（向导默认值即可）。
