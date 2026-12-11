# 极简模式重做 + 词表精简报告

日期：2026-12-12
设备：AVD Pixel_10_API_37（Android 37、x86_64、4 GB RAM）
模型：Qwen3.5-0.8B-MoE-A0.6B-Q4_K_M（524 MiB，磁盘流式，q4_0 KV，ctx 512 / 省内存模式）
提交：`66ba01d`（极简 Activity + 紧凑词表）

## 1. 极简模式：从「同一个 Activity 里换 Compose 页面」改成「独立进程 + 纯 framework View」

旧实现只是在主 Activity 里提前 return，渲染一个没有 MD3 装饰的 Compose 页面，实测 App PSS 没有下降
（和普通聊天页差 <1 MB，因为 Compose 运行时、framework 共享页已经加载）。

新实现（用户要求的方向）：

1. 点「加载模型」时，主 Activity 把模型 JSON + 引擎 id 通过 Intent 交给 `MinimalChatActivity`；
2. `MinimalChatActivity` 在 `android:process=":minimal"` 的独立进程里运行，只用
   `LinearLayout / TextView / EditText / Button / ScrollView`，**完全不加载 Compose / Material3**；
3. 主 Activity 调用 `finishAndRemoveTask()`，1.5 秒后 `Process.killProcess(Process.myPid())`，
   把整个主进程（Compose 运行时）释放掉；
4. 推理引擎由 `:minimal` 进程自己拉起（`EngineController.ensureServer`），引擎是 `:minimal` 的子进程；
5. 聊天走 `EngineController.streamChat`，所以层进度 / 生成速度 / 引擎指标都能复用；
6. 历史消息存 `files/minimal_chat.json`，退出再进还能接着聊。

界面（纯文本，无卡片/气泡/圆角/MD3）：

```
退出  模型名                       引擎 1.1.1
第 6/24 层 · 生成中 · 0 tok · 21s · 0.0 t/s
CPU 64% · 读 478.3 MB/s · 应用 32.5M · 引擎 60.2M · 可用 2259M
池 4.0 · 词表 15.4 · KV 3.4 · 峰值 60.9 MiB
你：hello

AI：Hello! ...
```

截图：`verify-minimal-mode/minimal-activity-idle.png`、`minimal-activity-generating.png`。

### 修复的一个关键 bug

主进程 `AppViewModel.onCleared()` 会调用 `EngineController.stop()`，而 `stop()` 里的
`killStaleEngineProcesses()` 会扫描 `/proc` 并杀掉**同 uid 的所有引擎进程**。进入极简模式时主 Activity
结束 → 主进程 ViewModel 清理 → 把 `:minimal` 进程刚拉起的引擎杀掉了，表现为「就绪后引擎立刻消失」。
修复：只杀「自己的子进程（ppid == myPid）」或「孤儿进程（ppid == 1）」的引擎，不动同一 App 其他进程的引擎。

## 2. 内存实测（同一引擎、同一模型）

| 指标 | 旧 Compose 极简页 | 新 :minimal Activity |
|---|---:|---:|
| App 进程 PSS（空闲） | 50.9 – 57.1 MB | **33.3 – 33.7 MB** |
| App 进程 PSS（生成中） | 53 – 59 MB | **~34 MB** |
| 引擎 RSS（空闲） | 27.6 – 28.2 MB | **23.6 – 29.2 MB** |
| 引擎 RSS（生成中） | ~70 – 82 MB | **60 – 61 MB**（峰值 68–69） |
| 合计（空闲） | ≈79 – 85 MB | **≈57 – 63 MB** |
| 合计（生成） | ≈123 – 141 MB | **≈94 – 95 MB** |

即：**App 侧省 ~20 MB，生成期总量省 ~30 MB**。App 侧剩下的 33 MB 里主要是 framework 共享页和
Android 运行时（`dumpsys meminfo` 里 System/Code 占大头），纯 View 已经接近这个进程的下限。

## 3. 词表精简（token table）

`llama_vocab::token_data` 原来是每个 token 一个 `std::string`（40 B/token）。Qwen3.5 词表 248,320 个
token，仅这个 vector 就约 9.9 MB。改为：

- 所有 token 文本放进一个连续 arena（每条 NUL 结尾）；
- 每个 token 只存 `uint32` 起始 offset（结束 offset 由下一条给出）+ `float` score + `uint8` attr；
- `token_data` 变成按需返回的 `string_view` 视图（`id_to_token[i].text` 用法保持不变）；
- 排序索引、BPE merge 表、special token 检测逻辑不变。

结果：

| 指标 | 改动前 | 改动后 | 节省 |
|---|---:|---:|---:|
| 引擎 `vocab_delta`（/metrics） | 18.2 – 18.7 MB | **15.4 MB** | ~2.8 – 3.3 MB |
| 引擎空闲 RSS（Android） | 27.6 – 28.2 MB | **23.6 MB** | ~4 MB |
| 宿主机引擎空闲 RSS | 66,432 KB | **59,060 KB** | **7.2 MB** |

正确性：在宿主机用同一模型、temperature=0、seed=42 对 3 个 prompt（英文/中文/代码风格）做贪心生成，
改动前后输出逐字节一致；Android 上生成的中文/英文回复也正常。

注意：目前只在 Qwen3.5（BPE）上做了 tokenizer 等价验证；SPM/RWKV/hybriddna 路径代码已适配并通过编译，
但还需要各一个模型做回归（建议后续用 Llama-3.2-1B 和 RWKV 小模型各跑一次）。

## 4. 相关提交

- `66ba01d`：`:minimal` 独立进程 Activity（纯 View）、紧凑 token table、修复主进程清理误杀引擎
- 三 ABI 引擎已用新词表重建（x86_64 / arm64-v8a / armeabi-v7a）
- APK：`app/build/outputs/apk/release/app-release.apk`

## 5. 下一步建议

- 极简进程可以进一步去掉 `EngineController` 里没用到的状态（当前已很小，收益有限）；
- 词表还能再省一点：arena 里的 token 文本可以和 GGUF 元数据合并/压缩，但收益 <2 MB；
- 更值得做的是生成期内存：recurrent state 19.7 MB 是模型固定的，compute buffer 已随 ctx/ubatch 降过。
