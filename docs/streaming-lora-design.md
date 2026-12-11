# 流式 LoRA 微调研究与设计

日期：2026-12-12
关联：`docs/finetune-132-fix.md`（现有 qvac 微调后端的兼容性问题）

## 1. 目标

在手机/端侧做 LoRA 微调，但内存、存储和功耗都受限。当前 qvac 后端是「把模型全部权重 +
Vulkan 训练」的路线，对设备要求高（Vulkan 1.2、较新 arm64、CPU 需要 i8mm/dotprod），
老设备直接 SIGILL。所谓「流式 LoRA」可以拆成三个层次，收益/难度递增：

| 层次 | 含义 | 内存收益 | 难度 |
|---|---|---|---|
| A. 流式数据集 | 训练样本边读边 tokenize，不在内存里保留整个数据集 | 数据集内存 → 常数 | 低 |
| B. 流式训练/持续学习 | 数据持续到达，micro-batch 在线更新 + 检查点/回放 | 训练状态可中断/恢复 | 中 |
| C. 磁盘流式权重训练 | 冻结基座权重放磁盘，LoRA 参数在内存，逐层流式前向/反向 | 基座权重内存 → 单层窗口 | 高（研究项） |

## 2. 现状（qvac / llama.cpp 训练）

- `llama-finetune-lora`（qvac fork）用法：`-m model.gguf -f dataset.jsonl -c ctx -b batch
  --lora-rank --lora-alpha --num-epochs --output-adapter`，支持 `--checkpoint-save-steps`
  和 `--checkpoint-save-dir`。
- 数据集是文件路径（JSONL/纯文本），训练器内部一次性/分块读取；数据集本身通常不大
  （几千条对话），所以层次 A 对手机内存影响有限，主要收益是**大文件/长文本数据**和**边下边训**。
- LoRA 参数本身很小（rank 8、q/k/v/o + MLP 投影，0.5B 模型约几 MB），真正占内存的是：
  基座权重（Q4 0.5B ≈ 0.5 GB）、激活、优化器状态（Adam 对 LoRA 参数 ×2，几 MB）。
- 因此手机上微调的瓶颈是**基座权重和 GPU/Vulkan 兼容性**，不是 LoRA 本身。

## 3. 方案 A：流式数据集（建议先做，1–2 天）

设计：

1. `DatasetStream`：按块读取 JSONL（例如 1 MB），逐行解析、tokenize、放入固定大小 shuffle
   buffer（如 256 条），训练循环按 batch 取用；
2. tokenize 结果只保留 token id 数组（每条样本几百 B–几 KB），不保留原始文本；
3. 断点续训：记录 `(file, byteOffset, sampleIndex, step)`，checkpoint 时写入；
4. 对 App 端：`FineTuneDataset` 目前把 SAF 文件复制到私有目录（`copyToPrivate`），大文件会
   双倍占用存储；可改成「边复制边训练」或直接按 URI 分块读取（`ContentResolver.openInputStream`
   + `BufferedInputStream`），训练器通过 FIFO/临时分块文件消费；
5. 收益：内存从「数据集全量」降到「shuffle buffer + 当前 batch」；存储从 2× 降到 1×。

实现位置：`finetune/FineTuneDataset.kt` + `FineTuneCommandBuilder`（把数据集换成流式文件/
命名管道）+ 训练器读取逻辑（若训练器只接受普通文件，可由 App 写一个「按需增长」的临时文件，
训练器读到 EOF 后等待新数据，或分多个 shard 顺序喂）。

## 4. 方案 B：持续/增量训练（2–4 周）

- 维护「adapter 版本 + 数据游标」：每次有 N 条新样本就做 K 步增量训练，产出新 adapter；
- 回放缓冲（replay buffer）防止灾难性遗忘：保留旧样本的 token id 数组，按比例混入；
- 用现有 `--checkpoint-save-steps` 做原子 checkpoint，App 侧记录 manifest（数据范围、step、loss）；
- 推理侧热切换 adapter（qvac 支持直接加载 adapter，无需 merge）；
- 风险：端侧长时间训练发热/耗电，需要前台服务 + 温控降频 + 断点续训。

## 5. 方案 C：磁盘流式权重训练（研究项，最贴合 Diskinfer）

思路：LoRA 训练时**基座权重是冻结的**，只有 LoRA 参数和激活需要常驻内存。把基座权重
放在磁盘（GGUF 原文件即可），按层流式读取：

```
for step:
  for layer in 0..L-1:
    weights = stream_layer(layer)        # 复用 llama-disk 的 arena + GET_ROWS 行窗口
    forward(x)                           # 用 weights 计算该层前向，保存激活
  loss = ...
  for layer in L-1..0:
    weights = stream_layer(layer)        # 反向需要同一层权重（可缓存最近一层/预取下一层）
    backward(grad, weights)              # 只更新 LoRA 参数（小），基座权重梯度不需要
```

- 内存：单层权重窗口（例如 0.5B/24 层 ≈ 21 MB Q4）+ 激活（batch × ctx × hidden，几 MB）
  + LoRA 参数（几 MB），**不需要把 0.5 GB 基座全部放进 RAM**；
- 磁盘：每步至少读一遍基座（0.5 GB）。手机 UFS 3.1 顺序读约 1–2 GB/s，
  0.5B Q4 每步 ≥0.25–0.5 s 纯 I/O；加上 CPU 前向/反向，每步 1–3 s 是可接受的演示级速度；
  8B 模型（4.5 GB）每步 ≥2.5–4.5 s，只适合少量 step 的个性化微调；
- 关键工程点：
  1. 复用 `llama-disk` 的 arena/LRU/GET_ROWS 行窗口与 O_DIRECT 支持；
  2. 前向和反向对同一层权重复用（先 forward 全部层并保存激活，再 backward 时按层重新读；
     或者反向阶段保留一个「层权重环形缓存」，用内存换 I/O）；
  3. 预取：反向读第 L-1 层时预取第 L-2 层，和 Diskinfer 推理的跨层预取类似；
  4. 量化权重反量化到 FP16/BF16 做训练计算，反量化窗口复用 arena；
  5. LoRA 参数与优化器状态常驻内存（几 MB），checkpoint 写 adapter（GGUF）。
- 风险：训练精度（Q4 基座 + LoRA 是否够）、反向传播的数值稳定性、Android 热/功耗、
  以及需要修改 llama.cpp 训练代码（当前 fork 只有推理的 disk 路径，没有训练路径）。
- 建议先做 P0 验证：在宿主机用 0.5B Q4 模型 + LoRA rank 8，按层流式加载基座，
  跑 20–50 step，对比「全量加载」与「流式加载」的 loss 曲线和每步耗时；再决定是否移植到 Android。

## 6. 与现有工作的结合

- 现有 `llama-disk` 已解决「推理时基座权重不常驻内存」，方案 C 是把同一思路用到训练；
- 现有极简模式/省内存模式证明：手机内存瓶颈主要在运行时和权重，LoRA 参数不是问题；
- 132 修复先把「不兼容设备」挡在训练前，避免用户把 SIGILL 当成模型/数据问题；
- 允许下载微小模型（Qwen3.5-0.8B、SmolLM-135M 等）用于 P0 验证；0.5B Q4 已在本机可用。

## 7. 建议排期

1. P0（本周）：0.5B Q4 + LoRA rank 8，在宿主机验证「逐层流式加载基座」的前向/反向可行性与耗时；
2. P1（1–2 周）：Android 侧接入流式数据集（方案 A）+ 断点续训；
3. P2（2–3 周）：把 P0 的流式权重训练移植到 llama.cpp fork（复用 llama-disk arena），
   先在 x86_64 模拟器验证，再上真机；
4. P3：持续学习（方案 B）+ adapter 热切换 + 温控/前台服务。
