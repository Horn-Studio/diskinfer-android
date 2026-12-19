# 远程 GGUF 分片推理工具

## 1. 切片

```bash
python tools/remote/shard_gguf.py path\to\model.gguf path\to\out --shard-mb 32
```

输出：
- `manifest.json`：模型总大小、header 字节数、每个分片的 offset/length/sha256
- `chunks/00000.bin` ...：固定 32 MiB 分片

## 2. 启动测试服务

```bash
python tools/remote/serve_shards.py path\to\out --port 19081
# 需要 Basic Auth 时：
python tools/remote/serve_shards.py path\to\out --port 19081 --auth user:password
```

- `GET /manifest.json`
- `GET /model`，支持 `Range: bytes=start-end`，跨分片重组
- `GET /chunks/00000.bin`

## 3. 在 App 中挂载

设置 → 远程模型（网盘）：
- manifest URL：`http://<host>:19081/manifest.json`
- Cloudreve/WebDAV 可填用户名/密码，App 代理会转发 Basic Auth；尚未在真实 Cloudreve 实例验证
- 挂载后主模型库会出现 `<model> (远程)`；本地只保留 `header_bytes` 的稀疏文件，其余字节在推理时按 Range 读取。

## 当前限制

- 已实测 HTTP 直链 + Python Range 服务 + diskinfer 远程读取。
- WebDAV/Cloudreve 的 Basic Auth 代理路径已在本机模拟服务上验证（App 本地代理 → 上游 Range）。
- 第三方网盘的 WebView 抓取只做了通用页面扫描；各家网盘的专用直链脚本仍需逐个适配。
- 分片目前是固定 8–32 MiB 块，不是按 GGUF tensor 自动分层。
