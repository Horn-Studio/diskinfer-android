# Qwen4 35B 热专家缓存调研报告

日期：2026-12-12
模型：`Qwen4-35B-A3B-UD-Q2_K_XL`（2 分片，27.68 GB，qwen4exp，41 blocks / 引擎 40 层，256 专家/层，top-8，PLE 张量 10.9 GB）
测试：Windows 宿主机，NVMe，8 线程，arena 32 MiB，`--moe`，O_DIRECT

## 1. 兼容性结论（必须先修）

- 不开 `--moe`：arena 64 MiB 时 MoE 节点要求 98 MiB 的整专家张量 → 进程访问违例崩溃。
- 开 `--moe` + arena 32 MiB：正常加载（0.4 s）和生成；**App 必须在检测到 `qwen4exp` 时自动加 `--moe` 并把 arena 下限提到 32 MiB**。
- PLE 词表（`per_layer_token_embd`，10.9 GB）已经走磁盘流式 + 行窗口，实测只读 ~32 MiB/token，不需要常驻。
- 单 token 读盘约 **2.6–2.9 GB**；生成速度约 **0.9–1.0 tok/s**（8 线程）。

### 每 token 读盘构成（trace 实测）

| 项 | 每 token 约 |
|---|---:|
| MoE 专家切片（8/256×40 层） | ~1.2 GB |
| output.weight（输出投影） | ~0.4 GB |
| attention/dense（qkv、q、o、ssm、indexer、共享专家等） | ~0.7 GB |
| PLE 行 | ~0.03 GB |
| 合计 | ~2.4–2.6 GB |

## 2. 热专家缓存实测（已实现 opt-in 引擎功能）

引擎新增（环境变量）：

- `LLAMA_DISK_HOT_MB=<大小>`：热专家缓存预算（0=关）
- `LLAMA_DISK_HOT_WARMUP`（默认 4 token）、`LLAMA_DISK_HOT_REFRESH`（默认 4 token）
- `LLAMA_DISK_HOT_MODE=lru|epoch`：LRU 按需缓存 / 每 4 token 频率重建
- 独立于 arena 的 RAM 缓存，按“每层 top-K 专家（gate+up+down 整体）”缓存

### 实测（同一 prompt，12 token）

| 配置 | 命中率 | 省读盘 | 生成速度 |
|---|---:|---:|---:|
| 无缓存 | - | - | 0.94–0.97 tok/s |
| 热专家 64 MB（epoch） | 5.8% | 292 MiB/12 tok | ~0.94 |
| 热专家 256 MB（epoch） | 14.6% | 972 MiB/12 tok | ~0.94 |
| 热专家 512 MB（epoch） | 21.5% | 1434 MiB/12 tok | **0.98** |
| 热专家 1024 MB（LRU） | ~30% | 2023 MiB/12 tok | ~0.94 |
| arena 1024 MB（无热专家） | - | 读盘不变 | 1.05 |

### 专家选择分布（3 个不同 prompt，24 token，解析引擎 trace）

- 每层 top-K 专家对后续选择的覆盖率（416 MB = K=8）只有 **18–27%**；
- K=16（832 MB）→ 36–40%，K=32（1.66 GB）→ 51–56%；
- 跨对话 top-8 重合度（Jaccard）只有 **2.7%–10.7%**，热专家集合基本不能跨对话复用。

**结论：按现有“每层 top-K 热专家”方案，512 MB 预算下最多约 20% 命中、~4% 提速，1 GB 时约 30% 命中，仍不到 50%，投入产出比低。**

## 3. 更有希望的方向（建议）

1. **常驻固定权重缓存**：output.weight（0.4 GB/token）+ attention/dense（0.7 GB/token）是**每个 token 必读**的固定权重，全部命中率 100%。在 8–12 GB 设备上允许 1 GB 常驻缓存，理论上可省 ~40% 读盘、显著提速；比热专家确定得多。
2. **输出层/注意力权重单独量化或分块常驻**（例如只把 output.weight 的 417 MB 常驻，收益 ~15%）。
3. 热专家缓存保留为“小预算补充”（64–256 MB），或干脆只做固定权重常驻缓存，弹窗文案相应改为“权重缓存”。

## 4. 产物

- 引擎实现：`src/llama-disk.cpp`（`LLAMA_DISK_HOT_*`、`hot_tick`、专家 trace），宿主机构建通过；Android 引擎尚未重建。
- 调试/采集：`LLAMA_DISK_MOE_TRACE=1`（专家 id）、`LLAMA_DISK_TRACE_TENSORS=1`（每张量读盘）、`LLAMA_DISK_VERBOSE=1`（热缓存 epoch 日志）。
- 专家分布分析脚本：可复跑（见本报告数据来源）。

## 5. 待用户决策

- 是否把缓存功能从“热专家”改为/扩展为“固定权重常驻缓存”（推荐）？
- 若保留热专家，预算上限/默认值按 RAM（4G→64、8G→128、12G+→256 MB？）还是更大？
- 固定权重缓存目标设备 RAM 档位与默认预算（建议 8 GB→512 MB，12 GB→1 GB，16 GB→1.5 GB）？
