# 桌面端远程连接协议（给 Android 对接用）

来源：`F:\Diskinfer\windows-app` 新增的「远程连接」功能（Windows PC 通过局域网
HTTP Range 把 GGUF 模型流式提供给 Android）。
桌面端源码只改了 `F:\Diskinfer\windows-app`，本目录其它部分未改动。

完整中文文档（含 UI 截图、实测记录、限制）：
`F:\Diskinfer\windows-app\docs\remote-connection.md`

## 启动桌面端

```powershell
cd F:\Diskinfer\windows-app
python launcher.py --no-window --port 8790
```

浏览器打开 `http://127.0.0.1:8790` → 侧栏「远程连接」→ 选择 GGUF → 开始。
可选填端口（默认 8765）与 Token。远程服务监听 `0.0.0.0:<端口>`，
Web UI 仍只监听 `127.0.0.1`。

## Android 需要替换的旧逻辑

Android 端旧的 `RemoteModelManager.mount(manifestUrl, user, pass)`（下载 manifest +
稀疏文件 + 本机 Range 代理）应替换为：

1. 用户输入 PC IP → 扫描端口，推荐先 `GET http://<ip>:<port>/health`
   （公开，无需 token），返回 `service == "diskinfer-desktop-remote"` 即命中。
2. 读取 `GET /api/remote/models`（启用 token 时需 `Authorization: Bearer` 或 `?token=`）。
3. 对目标模型读取 `GET /api/remote/manifest/<id>`，按清单为每个分片建立本地稀疏文件/
   Range 代理（`url` 已经是绝对地址，Android 直接使用，不要再自行拼 IP）。
4. 引擎侧按 llama.cpp split GGUF 命名加载第一分片即可；清单 `size` 是第一分片长度，
   `total_size` 是全部之和；`header_bytes` 是建议预取的头部窗口
   （`min(32 MiB, 第一分片大小)`），`shard_bytes` 固定 32 MiB。
5. 分片读取使用 `GET|HEAD .../api/remote/model/<id>/<index>`，必须支持：
   - `200` 全文件、`206` + `Content-Range`、`416` + `Content-Range: bytes */size`
   - `bytes=START-END`、`bytes=START-`、`bytes=-SUFFIX`
   - `HEAD` 探测（带 Content-Length，无 body）
6. 停止：桌面端页面「停止共享」（或 `POST /api/remote/stop`）。

## 桌面端控制面（本机 UI 端口，127.0.0.1:web_port）

- `GET /api/remote/models`
- `POST /api/remote/add`      `{"path": "..."} ` 或 `{"paths": [...]}`（自动收齐 `-00001-of-000NN`）
- `POST /api/remote/split`    `{"id": ..., "shard_mb": 2048, "out_dir": "..."}`（单文件拆成 llama.cpp split GGUF，可选）
- `POST /api/remote/start`    `{"id": ..., "port": 8765, "token": "optional"}`
- `POST /api/remote/stop`     `{"id": ...}`
- `GET  /api/remote/status/<id>`
- `GET  /api/remote/qr?data=<url>`（SVG，页面用）

## 远程服务（0.0.0.0:<port>，Android 访问）

- `GET /health`（公开）
- `GET /api/remote/models`（token 保护）
- `GET /api/remote/manifest/<id>`（token 保护）
- `GET|HEAD /api/remote/model/<id>/<shardIndex>`（token 保护，HTTP Range）
- 其它方法只返回 405；服务只读。

## 已实测（Windows + 本机 LAN IP）

- 51/51 协议自测通过（add/start/manifest/200/206/416/HEAD/token/端口顺延/拆片/停止）；
- 532,517,120 B 真实模型远程完整下载，SHA-256 一致；服务进程内存 32.5–34.6 MB；
- 8 并发分片范围读取拼接校验一致；
- 拆片输出被 diskinfer/llama.cpp 引擎直接加载成功（5 分片，0.9s 就绪）；
- 本机通过 `http://192.168.1.10:8765` 访问 health/manifest/Range 通过；
  真机 Android 访问需在 Windows 防火墙放行实际 TCP 端口。

## 注意

- 端口可能因占用而自动顺延，Android 必须使用接口返回/`health` 返回的端口。
- 启用 Token 后除 `/health` 外都需要 header 或 `?token=`。
- 服务是明文局域网 HTTP，不要暴露到公网；一次只共享一个模型。
