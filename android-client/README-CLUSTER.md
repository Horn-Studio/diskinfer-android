# Horn AI.Studio dev — 手机集群协同推理

包名保持 `com.hornstudio.diskinfer`，显示名 **Horn AI.Studio**，版本 `dev`。

## 构建

```powershell
# native 引擎（arm64 真机 / x86_64 模拟器）
F:\Diskinfer\build\build-android.ps1 -Abi arm64-v8a -Target llama-diskui
F:\Diskinfer\build\build-android.ps1 -Abi x86_64 -Target llama-diskui
# 产物分别复制到 app/src/main/jniLibs/<abi>/libdiskinfer-engine.so

$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
cd F:\Diskinfer\android-client
.\gradlew.bat assembleDebug              # 通用 APK
.\gradlew.bat assembleDebug -Px86Only    # MuMu / x86_64 模拟器专用
.\gradlew.bat assembleDebug -Parm64Only  # 真机专用
```

> MuMu 的 ABI 列表会把通用 APK 选成 `arm64-v8a`，因此 MuMu 测试请安装 x86-only APK。

## 集群使用

1. 三台设备安装同一 x86_64/arm64 版本 APK，连接同一局域网。
2. 主设备：集群 → 主设备 → 创建协同组；副设备：集群 → 副设备 → 直接加入（UDP 发现可免配对码）。
3. 主设备点「开始协同推理」，会按设备内存/CPU/负载自动生成 **N 段连续层区间**：
   - 第 1 台副设备：`0..s0`
   - 第 2 台副设备：`s0+1..s1`
   - ……
   - 主设备：最后 3 层 + `output/sampling`
4. 主设备自动拉起所有副设备引擎；副设备强制进入监视器，不能退出；主设备负责开始/释放。
5. 副设备之间由 native worker 直接串联 hidden state，不需要主设备逐层转发：
   `master -> worker0 -> worker1 -> ... -> workerN -> master`
6. 主设备聊天/API 走完整链路；释放集群/卸载模型会广播 stop，所有副设备回主界面。

## 分层 chain 协议

- worker 启动参数：
  ```text
  --cluster-worker <port>
  --cluster-start <startLayer>
  --cluster-end <endLayer>
  --cluster-next <nextWorkerIp>:<port>
  ```
- 首 worker 接收 master 的 `P`/`T` token 命令，计算本段层后把 hidden 发给下一 worker；
- 中间/末尾 worker 接收上游 `E`/`X` hidden 命令，用 embedding batch 从 `startLayer` 继续计算；
- 最后一个 worker 把最终 hidden 逐级返回，master 从 `split+1` 层继续到输出；
- 每段 worker 只跑自己的层区间，`LLAMA_CLUSTER_LAYER_START/END` 在图里生效。

## 已实现/已验证（三 MuMu：1 主 + 2 从）

- 主设备星型控制面、UDP 10 秒发现、免码加入、端口可配置；
- 一键给所有在线副设备分发完整/分片模型，SHA-256 校验和 arch 回填；
- 自动加权分层，主设备保留后缀层；副设备无启动/分发按钮；
- 主设备统一拉起、强制监视器、释放/卸载广播 stop；
- 三机真实 chain：
  ```text
  主设备 .10：21..23 层
  从设备 .18：0..10 层
  从设备 .17：11..20 层
  ```
  输入 `Hi`，输出 `Hello!`，2 tokens / 4.4 s，首 token 3.7 s；
  两台从设备监视器都显示自己的层区间和 token 数；
- 副设备前台服务防杀（实测 >6 分钟存活）；
- root 后引擎 OOM 防杀。

## 已知限制

- 目前是 **pipeline 串联**，不是张量并行；单 token 延迟随副设备数量增加；
- 副设备仍需各自持有完整 GGUF（后续可只保留分片层）；
- 分片损坏/缺失恢复仍是基础实现；
- 弱设备（2 核 / 1.7 GB）prefill 较慢；可用「设置 → 使用聊天模板」关闭模板减少固定 token 开销；
- arm64 引擎已编译，但尚未在 arm64 真机做三机 chain 验证；
- 通用 APK 在 MuMu 上会选 arm64，需用 x86-only APK 测试；
- 无鉴权，依赖配对码和局域网。

## APK

- x86_64（MuMu）：`F:\Diskinfer\releases\android-apk\HornAI-Studio-dev-x86_64.apk`
  SHA256 `7AD4A5DC31CD922ABCF52AC748524EAC3B72620BE3A7CDFA20DCC48967CDD9D8`
- arm64（真机）：`F:\Diskinfer\releases\android-apk\HornAI-Studio-dev-arm64.apk`
  SHA256 `4319A0678B513CEF028274B8B0DC47F0C4A5B5FF8133F17BFBAAF876A3746429`

## armv7 集群支持

- `armeabi-v7a` 导航保留「集群」页；「创造」「微调」仍因原生后端只提供 arm64 而隐藏。
- 原生 `libdiskinfer-engine.so` 已用统一 llama.cpp fork 重新构建，包含
  `--cluster-master` / `--cluster-worker` / `--cluster-split` / 分层链路参数。
- arm64 与 x86_64 引擎也同步重新构建；通用 APK 内三套 ABI 都能进入集群页。
- 注意：armv7 集群目前仍是 CPU 分层推理，速度取决于设备算力；尚未在 armv7 真机做三机链路实测。
