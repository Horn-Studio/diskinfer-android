# PLE 词表多设备拆分（1.2.0）

Qwen4 35B 的 PLE（per-layer token embedding）表是一个 10.9 GB 的巨大查表张量
（`per_layer_token_embd.weight`，160,003,584 行 × 72 B，单独放在 `-00002-of-00002.gguf`）。
1.2.0 起，集群推理可以把它按行均分到多台设备：每台只保存自己那一份（稀疏 slice 文件），
推理时缺的行通过局域网从其他设备实时取。

## 1. 设计

- **按行切分**：总行数来自 PLE 张量 `ne[1]`；第 i/N 片拥有
  `[floor(rows*i/N), floor(rows*(i+1)/N))` 行。
- **slice 文件**：每台设备拿到一个“稀疏 PLE GGUF”——逐字节复制原 PLE 文件头
  （tensor 形状/类型/split 元数据不变），文件逻辑大小与原文件相同，但只写入本片行，
  其余区域是空洞。这样引擎仍可把它当作合法 PLE-only shard 装载，本地行偏移也保持不变。
- **引擎行路由**：`llama-disk` 的 GET_ROWS 快速路径对 PLE 张量改成：
  唯一行去重后，本地行 `read_exact` 读 slice；其他行按 owner 分组，通过 TCP 行服务
  向对应设备请求，写入 compact gather 块并重映射 ids。
- **装载**：引擎新增 `LLAMA_DISK_EXTRA_SHARDS`（`;` 分隔）→
  `llama_model_load_from_splits([backbone, extra...])`；loader 新增
  `LLAMA_MODEL_EXPLICIT_SPLITS`，按给定顺序把额外 PLE slice 当作 split.no 校验过的
  backbone/extra 文件，避免文件名自动推导。

## 2. 引擎环境变量契约

| 变量 | 含义 |
|---|---|
| `LLAMA_DISK_PLE_SPLIT=i/N` | 本机是第 i 片（0 起），N 台设备 |
| `LLAMA_DISK_PLE_SERVE=port` | 本机 PLE 行服务端口（缺省不服务） |
| `LLAMA_DISK_PLE_SERVERS=idx@host:port,...` | 所有设备的行服务地址；`i@self` 表示本机 |
| `LLAMA_DISK_PLE_LOCAL_ROWS=start:count` | 可选，显式覆盖本地行范围 |
| `LLAMA_DISK_EXTRA_SHARDS=path[;path...]` | 额外 GGUF shard（本机 PLE slice） |
| `LLAMA_MODEL_EXPLICIT_SPLITS=1` | 显式 splits 模式（engine 自动设置） |

行服务协议：连接后发 `PLE <n>\n` + n 个 little-endian int64 行号；服务端返回
`n * row_bytes` 原始量化行字节（按请求顺序），然后关闭。客户端 20 s 超时、按 owner
分组批量请求、失败重试（默认 60 s）。

## 3. 宿主机验证（已实际跑通）

模型：`Qwen4-35B-A3B-UD-Q2_K_XL`（backbone 15 GB + PLE 10.73 GiB）。
把 PLE 文件按行切成 2 片（`work/ple-split/slice-{0,1}.gguf`，各实际占用 5.365 GiB）。

- **A（baseline）**：backbone + 完整 PLE 文件，greedy prompt "The capital of France is"
  6 token → `" Paris. The capital of France"`。
- **B**：split 0/2，只做 PLE 行服务（5031）。
- **C**：split 1/2，backbone + slice-1，从 B 取远端行；同样 prompt → 输出与 A
  **逐字节完全一致**（`" Paris. The capital of France"`，usage 5/6/11，finish=length）。
  C 日志：`local_rows=224 remote_rows=224 remote_bytes=16128 fetches=22 failures=0`；
  B 服务行数与 C 拉取行数严格相等。
- **负测**：只起 C 不起 B → 重试后明确返回 HTTP 500
  `PLE remote row fetch failed during prefill`，不会静默读错。

已知非阻塞问题：同一 GET_ROWS 节点的延迟线程可能重复安装 gather，导致每 token
重复取 2–4 次（每次 8 行 × 72 B），仅性能开销、输出不受影响；彻底修复需要图执行代次，暂列为 TODO。

## 4. Android 集群接入

- 集群页主设备卡片新增「PLE 词表拆分到多设备」开关（本地模型 + 内置磁盘流式引擎才可用）。
- 点「开始协同推理」时，主设备：
  1. 找到当前模型的 PLE 分片文件（`shardPaths[1]` 或同目录 `-00002-of-0000N.gguf`）；
  2. 解析 PLE 布局（rows / row_bytes / header 长度）；
  3. 在本地生成自己的 slice（`filesDir/ple-slices/ple-slice-0-of-N.gguf`）；
  4. 通过现有集群分块传输把每台副设备的 slice 发过去（稀疏文件，只传 header + 本片行）；
  5. 给每台设备下发带 PLE 配置的启动命令（slice 文件名、index/count、服务端口、服务器列表）；
  6. 主设备引擎带 `LLAMA_DISK_EXTRA_SHARDS/PLE_*` 启动；副设备收到 slice 后等文件落盘再启动 worker。
- 端口：PLE 行服务默认从 39800 起，第 i 台用 `39800+i`。
- 要求：每台设备都已有完整模型文件（骨干 + 原 PLE 分片，用于生成/接收 slice）；
  2–8 台设备；纯局域网。

## 5. 局限

- 只支持 PLE 独立成 GGUF 分片的模型（Qwen4 35B）；普通单文件 GGUF 没有可拆的 PLE 表。
- 每台设备仍需完整 backbone（15 GB）——被省下的是 PLE 表（10.9 GB 总量按 N 均摊）。
- 首次启动要把总 PLE 数据（10.9 GB）按各片传一遍，之后只传推理时的缺失行（每 token 数 KB）。
- 尚未用两台真机 + 27 GB Qwen4 做端到端集群推理；引擎正确性已在宿主机双进程逐字节验证。
- 主 App 1.2.0 与完整版 1.2.0 都已内置新引擎（三 ABI），模拟器实测版本 1.2.0、集群页显示 PLE 开关。
- 混合版本集群不互通 PLE：主 App 1.2.0 的 PLE slice 走 chunked 传输，完整版 1.2.0 走旧的
  HORNSHARD2 通道；两版之间普通分层协作可用，但 PLE 拆分需两端同为 1.2.0 的同一发行分支。
- 主 App 的 PLE 拆分实现在 `3b21380`；完整版客户端为同版本移植，完整版 APK 见发布记录。

## 6. 1.2.0 发布

- 主 App 1.2.0：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.2.0.apk
  34,338,213 B，sha256 `2cb38424fcd74960abc7cabf6e514e5aadd362d7c5c31ca52c6c8182d0349369`
- 完整版 1.2.0：https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.2.0.apk
  86,490,529 B，sha256 `d18fafa41c8ae5a2be3d69b0fb8fec15816834f12c8facbfefd15681fe926405`
- manifest：sha256 `4ad9bdbe4f59eca58d532c7fca2cc2e723c66df8d76151148c87fde7a5e4fad8`
  （appVersion 1.2.0 / versionCode 9；engines/backends 不变；旧 1.1.1 标记 legacy 保留下载）
- 两个 App 都已在模拟器安装验证：版本 1.2.0、集群页显示「PLE 词表拆分到多设备」开关。
